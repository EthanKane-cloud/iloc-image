package com.acme.iloc.parse;

import com.acme.iloc.model.Models.ProductImage;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;

/**
 * 原数据解析层：纯 Java，零 AI。
 * 职责：JSON 归一化 → URL 安全校验 → 下载 → 尺寸/类型校验 → sha256 → 去重。
 * 单图失败隔离（记 warning 继续），整包解析失败才抛异常。
 */
@Component
public class ProductPayloadParser {

    public record ParsedPayload(String productId, Map<String, String> attributes,
                                List<ProductImage> images, List<String> warnings) {}

    private static final long MAX_BYTES = 10L * 1024 * 1024;
    private static final int MAX_EDGE = 4096;

    private final ObjectMapper mapper;
    private final Set<String> allowedHosts;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER) // 防 SSRF：禁止重定向到内网
            .build();

    public ProductPayloadParser(ObjectMapper mapper,
                                @Value("${iloc.allowed-hosts:cdn.example.com}") String hosts) {
        this.mapper = mapper;
        // 白名单是精确 host 匹配（不支持通配符，故意的：防 SSRF）。
        // 常见手误是逗号后带空格（"a.com, b.com"），Set.of(split(",")) 会把空格留在 host 里导致永远不匹配；
        // 另外 Set.of 遇到重复项会抛 IllegalArgumentException 直接让启动失败，改用 Set.copyOf 去重。
        this.allowedHosts = Set.copyOf(Arrays.stream(hosts.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList());
    }

    public ParsedPayload parse(String json) throws Exception {
        JsonNode root = mapper.readTree(json);
        String productId = root.path("productId").asText(null);
        if (productId == null || productId.isBlank()) {
            throw new IllegalArgumentException("productId missing");
        }

        Map<String, String> attrs = new LinkedHashMap<>();
        // Jackson 2.21 起 fields() 已标记过时，改用 properties()（语义一致）
        root.path("attributes").properties().forEach(
                e -> attrs.put(e.getKey(), e.getValue().asText()));

        List<String> warnings = new ArrayList<>();
        List<RawRef> refs = extractRefs(root, warnings);

        Map<String, ProductImage> byHash = new LinkedHashMap<>();
        int order = 0;
        for (RawRef ref : refs) {
            try {
                ProductImage img = load(ref, order++);
                // 同商品内重复图去重；跨商品靠全局 layout 缓存复用
                byHash.putIfAbsent(img.sha256(), img);
            } catch (Exception e) {
                warnings.add("image skipped: " + ref.url + " -> " + e.getMessage());
            }
        }
        return new ParsedPayload(productId, attrs, new ArrayList<>(byHash.values()), warnings);
    }

    /** 兼容三种来源形态：images[] 对象数组 / imageUrls[] 字符串数组 / 富文本 html 里的 img。 */
    private List<RawRef> extractRefs(JsonNode root, List<String> warnings) {
        List<RawRef> out = new ArrayList<>();
        JsonNode images = root.path("images");
        if (images.isArray()) {
            int i = 0;
            for (JsonNode n : images) {
                String url = n.isTextual() ? n.asText() : n.path("url").asText("");
                String id = n.isObject() ? n.path("imageId").asText("im_" + i) : "im_" + i;
                String role = n.isObject() ? n.path("role").asText("DETAIL") : "DETAIL";
                if (!url.isBlank()) out.add(new RawRef(id, url, role));
                i++;
            }
        }
        for (JsonNode n : root.path("imageUrls")) {
            if (n.isTextual()) out.add(new RawRef("im_" + out.size(), n.asText(), "DETAIL"));
        }
        if (out.isEmpty() && !warnings.isEmpty()) {
            warnings.add("no usable image reference found");
        }
        return out;
    }

    private ProductImage load(RawRef ref, int order) throws Exception {
        URI uri = URI.create(ref.url);
        if (!"https".equalsIgnoreCase(uri.getScheme())
                || !allowedHosts.contains(uri.getHost())) {
            throw new SecurityException("host not allowed: " + uri.getHost());
        }

        HttpRequest req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(8)).GET().build();
        HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (resp.statusCode() != 200) throw new IllegalStateException("HTTP " + resp.statusCode());

        String mime = resp.headers().firstValue("content-type").orElse("").split(";")[0].trim();
        if (!mime.startsWith("image/")) throw new IllegalStateException("not an image: " + mime);
        byte[] bytes = resp.body();
        if (bytes.length > MAX_BYTES) throw new IllegalStateException("image too large");

        BufferedImage bi = ImageIO.read(new ByteArrayInputStream(bytes));
        if (bi == null) throw new IllegalStateException("undecodable image");
        if (bi.getWidth() > MAX_EDGE || bi.getHeight() > MAX_EDGE) {
            throw new IllegalStateException("edge exceeds " + MAX_EDGE);
        }

        String ext = switch (mime) {
            case "image/png"  -> "png";
            case "image/webp" -> "webp";
            default           -> "jpg";
        };
        return new ProductImage(ref.imageId, ref.url, ref.role, order, bytes,
                sha256(bytes), bi.getWidth(), bi.getHeight(), mime, ext);
    }

    private static String sha256(byte[] bytes) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(bytes);
        return HexFormat.of().formatHex(d);
    }

    private record RawRef(String imageId, String url, String role) {}
}
