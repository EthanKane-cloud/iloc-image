package com.acme.iloc.agent;

import com.acme.iloc.adapter.BailianLayoutValidator;
import com.acme.iloc.model.Models.*;
import com.acme.iloc.model.MultimodalClient;
import com.acme.iloc.render.ImageRedrawService;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Agent 的四个动作工具。参数是 imageId / JSON 字符串，
 * 图片二进制走 ImageStore，绝不塞进 LLM 上下文（token 与序列化双重灾难）。
 *
 * 版本适配：0.3x 的 @Tool / @P 在 dev.langchain4j.agent.tool；
 * 1.x 若迁移到 dev.langchain4j.service.tool，改 import 即可，逻辑不变。
 */
@Component
public class LocalizationTools {

    /** 语言无关的版面缓存：5 个语种共享一次视觉调用。生产换 Caffeine/Redis + TTL 30d。 */
    private final Map<String, String> layoutCache = new ConcurrentHashMap<>();
    private final MultimodalClient client;
    private final ImageRedrawService redraw;
    private final ImageStore store;
    private final ObjectMapper json;

    public LocalizationTools(MultimodalClient client, ImageRedrawService redraw,
                             ImageStore store, ObjectMapper json) {
        this.client = client;
        this.redraw = redraw;
        this.store = store;
        this.json = json;
    }

    // ---------------------------------------------------------- 动作①：中文判定 + 版面分析

    /**
     * 动作①。整合百炼后「必须走的三步」：
     * 尺寸规整（28 对齐，避免模型内部缩放导致 bbox 漂移）
     *   → 视觉调用 → 强制归一 + 几何校验 → 缓存校验后的合法 layout JSON。
     *
     * 尺寸契约：模型看规整图，渲染用原图；归一化坐标是尺度无关的，
     * TextBox.toPixels(原图w, 原图h) 负责还原。
     */
    @Tool("分析商品图片：判定是否含中文，返回文字框归一化坐标、原文与版面属性（严格 JSON）")
    public String analyzeLayout(@P("图片ID") String imageId) {
        String cacheKey = imageId + ":" + Prompts.VERSION;
        return layoutCache.computeIfAbsent(cacheKey, k -> {
            ModelImage mi = toModelImage(store.getSource(imageId));
            String raw = client.vision(mi.bytes(), "image/png", Prompts.VISION_LAYOUT);
            ImageLayout parsed = read(raw, ImageLayout.class);
            ImageLayout safe = BailianLayoutValidator.validate(
                    parsed, mi.width(), mi.height(), BailianLayoutValidator.CoordSystem.AUTO);
            return write(safe);   // 缓存校验后的结果，不让非法坐标流进下游
        });
    }

    // ---------------------------------------------------------- 动作②a：翻译 / 简繁转换

    @Tool("把版面的中文文案翻译或转换为目标语种，返回译文 JSON；遵守品牌词表与长度约束")
    public String translateLayout(@P("版面 JSON") String layoutJson,
                                  @P("目标语种代码") String langCode) {
        Lang lang = Lang.of(langCode);
        ImageLayout layout = read(layoutJson, ImageLayout.class);
        Map<String, String> source = new LinkedHashMap<>();
        for (TextBox b : layout.boxes()) source.put(b.id(), b.text());

        Map<String, String> target;
        if (lang.convertOnly) {
            // zh-TW 不调翻译模型：简→繁 + 台湾地区用语本地化（生产接 OpenCC4j / 词表）
            target = new LinkedHashMap<>();
            source.forEach((k, v) -> target.put(k, toTraditional(v)));
        } else {
            String raw = client.text(Prompts.translate(layoutJson, lang.code, "Acme", "Acme,SKU,GB/T"));
            Translated rawObj = read(raw, Translated.class);
            target = new LinkedHashMap<>();
            for (Item it : rawObj.boxes()) target.put(it.boxId(), it.text());
        }

        List<TranslatedBox> boxes = new ArrayList<>();
        for (Map.Entry<String, String> e : source.entrySet()) {
            String text = target.getOrDefault(e.getKey(), e.getValue());
            // 不译词校验：品牌/型号必须原样出现，否则拒绝放行
            if (!lang.convertOnly && e.getValue().contains("Acme") && !text.contains("Acme")) {
                throw new IllegalStateException("glossary violated in box " + e.getKey());
            }
            boxes.add(new TranslatedBox(e.getKey(), text, List.of(), 0, lang.fontFamily));
        }
        return write(new Translation(lang.code, "glossary-v1", boxes));
    }

    // ---------------------------------------------------------- 动作②b：擦除 + 重绘

    @Tool("在原图上擦除中文并贴回译文生成新图，上传后返回对象存储 key（原图不变）")
    public String redrawImage(@P("图片ID") String imageId,
                              @P("版面 JSON") String layoutJson,
                              @P("译文 JSON") String translatedJson,
                              @P("目标语种代码") String langCode) {
        ImageLayout layout = read(layoutJson, ImageLayout.class);
        Translation tr = read(translatedJson, Translation.class);
        Lang lang = Lang.of(langCode);

        byte[] out;
        try {
            out = redraw.render(store.getSource(imageId), layout, tr,
                    store.getMime(imageId), extOf(store.getMime(imageId)));
        } catch (ImageRedrawService.UnrenderableBackgroundException
                 | ImageRedrawService.TextOverflowException e) {
            throw e; // 编排层捕获 → NEEDS_REVIEW
        } catch (Exception e) {
            throw new IllegalStateException("render failed: " + e.getMessage(), e);
        }
        // 生产把 productId 也放进 key；sha256 保证同图跨商品可复用、原图永不覆盖
        String key = "iloc/%s/%s/%s_v3.png".formatted(
                imageId, sha12(store.getSource(imageId)), lang.code);
        store.publish(key, out, "image/png");
        return key;
    }

    // ---------------------------------------------------------- 质检（新图回灌）

    @Tool("回灌新图做多模态质检：是否残留中文/译文溢出/遮挡商品主体，返回严格 JSON")
    public String qcImage(@P("图片ID") String imageId,
                          @P("目标语种代码") String langCode,
                          @P("对象存储 key") String objectKey) {
        String expected = "{\"lang\":\"" + langCode + "\",\"imageId\":\"" + imageId + "\"}";
        ModelImage mi = toModelImage(store.fetch(objectKey));   // 质检同样避免内部缩放
        return client.qc(mi.bytes(), "image/png", langCode,
                Prompts.qc(langCode, expected));
    }

    // ---------------------------------------------------------- 只读视图（给 Agent 挂的 Tool）

    /**
     * 只向 LLM 暴露只读动作。翻译/重绘有计费和副作用，只由外层状态机按固定顺序调用，
     * 避免模型自由循环把同一张图重画五次。
     */
    public static final class ReadOnlyTools {
        private final LocalizationTools delegate;

        public ReadOnlyTools(LocalizationTools delegate) { this.delegate = delegate; }

        @Tool("读取图片版面分析结果（带缓存，重复调用不额外计费）")
        public String analyzeLayout(@P("图片ID") String imageId) {
            return delegate.analyzeLayout(imageId);
        }

        @Tool("读取已生成图片的质检结论")
        public String qcImage(@P("图片ID") String imageId,
                              @P("目标语种") String langCode,
                              @P("对象 key") String objectKey) {
            return delegate.qcImage(imageId, langCode, objectKey);
        }
    }

    public ReadOnlyTools readOnlyView() { return new ReadOnlyTools(this); }

    /** 与编排层的 invalidateResults() 配对使用：切换验证场景 / 模型升版时清掉语言无关的版面缓存。 */
    public int invalidateLayoutCache() {
        int n = layoutCache.size();
        layoutCache.clear();
        return n;
    }

    // ---------------------------------------------------------- 内部工具

    /** 送给模型的图片：统一 PNG、28 对齐、不超过 maxPixels。绝不用于渲染。 */
    private record ModelImage(byte[] bytes, int width, int height) {}

    private static ModelImage toModelImage(byte[] original) {
        try {
            BufferedImage src = ImageIO.read(new ByteArrayInputStream(original));
            if (src == null) throw new IllegalStateException("undecodable image");
            BailianLayoutValidator.FitSize fit = BailianLayoutValidator.fitInputSize(
                    src.getWidth(), src.getHeight(), BailianLayoutValidator.DEFAULT_MAX_PIXELS);
            BufferedImage scaled = new BufferedImage(fit.width(), fit.height(),
                    BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = scaled.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(src, 0, 0, fit.width(), fit.height(), null);
            g.dispose();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            ImageIO.write(scaled, "png", bos);
            return new ModelImage(bos.toByteArray(), fit.width(), fit.height());
        } catch (Exception e) {
            throw new IllegalStateException("image preprocessing failed: " + e.getMessage(), e);
        }
    }

    public record Translated(List<Item> boxes) {}
    public record Item(String boxId, String text) {}

    private static final Map<String, String> TW = Map.of(
            "包邮", "免運", "内存", "記憶體", "无线", "無線",
            "耳机", "耳機", "限时", "限時", "直降", "直降",
            "质量", "品質", "网络", "網路", "充电", "充電");

    private static String toTraditional(String s) {
        String r = s;
        for (Map.Entry<String, String> e : TW.entrySet()) r = r.replace(e.getKey(), e.getValue());
        // 单字简→繁映射在生产由 OpenCC4j 完成，此处仅示意分支存在
        return r;
    }

    private static String extOf(String mime) {
        return mime != null && mime.contains("png") ? "png" : "jpg";
    }

    private static String sha12(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256").digest(bytes)).substring(0, 12);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private <T> T read(String s, Class<T> type) {
        try { return json.readValue(s, type); }
        catch (Exception e) { throw new IllegalArgumentException("bad model JSON: " + e.getMessage(), e); }
    }

    private String write(Object o) {
        try { return json.writeValueAsString(o); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
}
