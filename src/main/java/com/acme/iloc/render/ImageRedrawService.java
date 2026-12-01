package com.acme.iloc.render;

import com.acme.iloc.model.Models.*;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.*;
import java.util.List;

/**
 * 动作②后半：擦除中文 + 自适应贴回译文 + 编码。
 *
 * 这是全链路唯一的「确定性」环节，也是敢把结果发到线上的原因：
 * 不调用生成模型，不重画商品主体，只改文字框矩形内的像素，结果可单测、可复现、可回滚。
 * 模型只负责给「译文文本」，Java 侧是排版的最终权威（模型给的字号只作初值）。
 */
@Service
public class ImageRedrawService {

    private static final int PADDING = 3;
    private static final double OVERFLOW_TOLERANCE = 1.08;
    private static final double MIN_FONT_RATIO = 0.50;

    /** 复杂背景无法安全擦除，交给编排层转人工 / inpainting 兜底。 */
    public static class UnrenderableBackgroundException extends RuntimeException {
        public UnrenderableBackgroundException(String boxId, BgType t) {
            super("box " + boxId + " background=" + t + " cannot be erased safely");
        }
    }

    public static class TextOverflowException extends RuntimeException {
        public TextOverflowException(String boxId) {
            super("translated text still overflows box " + boxId + " at minimum font size");
        }
    }

    public byte[] render(byte[] original, ImageLayout layout, Translation tr,
                         String mime, String ext) throws Exception {
        Lang lang = Lang.of(tr.lang());
        BufferedImage src = ImageIO.read(new ByteArrayInputStream(original));
        if (src == null) throw new IllegalStateException("undecodable source image");

        BufferedImage img = new BufferedImage(src.getWidth(), src.getHeight(),
                BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.drawImage(src, 0, 0, null);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                RenderingHints.VALUE_TEXT_ANTIALIAS_LCD_HRGB);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);

        Map<String, TranslatedBox> translated = new HashMap<>();
        for (TranslatedBox b : tr.boxes()) translated.put(b.boxId(), b);

        // 按 y 排序，保证多框渲染顺序稳定（幂等）
        List<TextBox> boxes = new ArrayList<>(layout.boxes());
        boxes.sort(Comparator.comparingDouble(b -> b.bbox()[1]));

        try {
            for (TextBox box : boxes) {
                if (!box.erasureSafe() || box.compliance()) continue; // 编排层已挡，这里双保险
                TranslatedBox tb = translated.get(box.id());
                if (tb == null) continue;

                int[] r = box.toPixels(img.getWidth(), img.getHeight(), PADDING);
                erase(img, r, box.bgType() == null ? BgType.COMPLEX : box.bgType(), box.id());
                Fit fit = fitText(g, tb.text(), box, r, lang);
                if (fit == null) throw new TextOverflowException(box.id());
                drawText(g, fit, box, r);
            }
        } finally {
            g.dispose();
        }
        return encode(img, ext);
    }

    // ---------------------------------------------------------------- 背景擦除

    private void erase(BufferedImage img, int[] r, BgType type, String boxId) {
        switch (type) {
            case SOLID    -> eraseSolid(img, r);
            case GRADIENT -> eraseGradient(img, r);
            case TEXTURE, COMPLEX -> throw new UnrenderableBackgroundException(boxId, type);
        }
    }

    /** 取矩形外环 3px 像素的 RGB 中位数填充；中位数比均值抗噪点/抗描边残留。 */
    private void eraseSolid(BufferedImage img, int[] r) {
        int w = img.getWidth(), h = img.getHeight();
        List<Integer> rs = new ArrayList<>(), gs = new ArrayList<>(), bs = new ArrayList<>();
        for (int d = 1; d <= 3; d++) {
            for (int x = r[0]; x < r[2]; x++) {
                sample(img, x, Math.max(0, r[1] - d), rs, gs, bs);
                sample(img, x, Math.min(h - 1, r[3] + d), rs, gs, bs);
            }
            for (int y = r[1]; y < r[3]; y++) {
                sample(img, Math.max(0, r[0] - d), y, rs, gs, bs);
                sample(img, Math.min(w - 1, r[2] + d), y, rs, gs, bs);
            }
        }
        int fill = new Color(median(rs), median(gs), median(bs)).getRGB();
        for (int y = r[1]; y < r[3]; y++) {
            for (int x = r[0]; x < r[2]; x++) img.setRGB(x, y, fill);
        }
    }

    /** 上下边缘逐列线性插值，适合角标/渐变条上的文字。 */
    private void eraseGradient(BufferedImage img, int[] r) {
        int h = img.getHeight();
        int top = Math.max(0, r[1] - 2), bottom = Math.min(h - 1, r[3] + 2);
        for (int x = r[0]; x < r[2]; x++) {
            Color a = new Color(img.getRGB(x, top)), b = new Color(img.getRGB(x, bottom));
            for (int y = r[1]; y < r[3]; y++) {
                double t = (double) (y - r[1]) / Math.max(1, r[3] - r[1]);
                int c = new Color(
                        lerp(a.getRed(), b.getRed(), t),
                        lerp(a.getGreen(), b.getGreen(), t),
                        lerp(a.getBlue(), b.getBlue(), t)).getRGB();
                img.setRGB(x, y, c);
            }
        }
    }

    private static void sample(BufferedImage img, int x, int y,
                               List<Integer> rs, List<Integer> gs, List<Integer> bs) {
        Color c = new Color(img.getRGB(x, y));
        rs.add(c.getRed()); gs.add(c.getGreen()); bs.add(c.getBlue());
    }

    private static int median(List<Integer> xs) {
        if (xs.isEmpty()) return 255;
        Collections.sort(xs);
        return xs.get(xs.size() / 2);
    }

    private static int lerp(int a, int b, double t) {
        return (int) Math.round(a + (b - a) * t);
    }

    // ---------------------------------------------------------------- 字号自适应

    private record Fit(Font font, List<String> lines, int lineHeight, int totalWidth) {}

    /**
     * 二分搜索最大可容纳字号。俄文膨胀 1.3~1.5 时通常落到原字号的 0.6~0.75。
     * 不硬裁切：最小字号仍放不下就抛异常，转人工复核。
     */
    private Fit fitText(Graphics2D g, String text, TextBox box, int[] r, Lang lang) {
        int boxW = r[2] - r[0], boxH = r[3] - r[1];
        String family = resolveFont(lang.fontFamily);
        int hi = Math.max(8, box.fontSizePx());
        int lo = Math.max(8, (int) Math.floor(box.fontSizePx() * MIN_FONT_RATIO));
        Fit best = null;

        while (lo <= hi) {
            int mid = (lo + hi) / 2;
            Font f = new Font(family, Font.PLAIN, mid);
            FontMetrics fm = g.getFontMetrics(f);
            List<String> lines = wrap(text, fm, boxW * 1.0, lang.wordWrap);
            int lineH = Math.round(mid * 1.15f);
            int maxW = lines.stream().mapToInt(fm::stringWidth).max().orElse(0);
            boolean fits = maxW <= boxW * OVERFLOW_TOLERANCE
                    && lines.size() * lineH <= boxH * OVERFLOW_TOLERANCE;
            if (fits) {
                best = new Fit(f, lines, lineH, maxW);
                lo = mid + 1;                 // 还能更大？继续上探
            } else {
                hi = mid - 1;
            }
        }
        return best;
    }

    /** en/ru 按词断行；ja/ko/zh-TW 无空格，按字符断行。 */
    static List<String> wrap(String text, FontMetrics fm, double maxWidth, boolean wordWrap) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isBlank()) return List.of("");
        List<String> tokens = wordWrap
                ? new ArrayList<>(Arrays.asList(text.trim().split("\\s+")))
                : new ArrayList<>(List.of(text.trim().split("")));
        if (tokens.isEmpty()) return List.of("");

        StringBuilder line = new StringBuilder();
        for (String tk : tokens) {
            String sep = wordWrap && line.length() > 0 ? " " : "";
            String candidate = line + sep + tk;
            if (fm.stringWidth(candidate) <= maxWidth || line.length() == 0) {
                if (line.length() > 0) line.append(sep);
                line.append(tk);
            } else {
                out.add(line.toString());
                line = new StringBuilder(tk);
            }
        }
        if (line.length() > 0) out.add(line.toString());
        return out;
    }

    // ---------------------------------------------------------------- 贴图

    private void drawText(Graphics2D g, Fit fit, TextBox box, int[] r) {
        g.setFont(fit.font());
        FontMetrics fm = g.getFontMetrics(fit.font());
        Color color = parseColor(box.textColorHex());
        int boxW = r[2] - r[0], boxH = r[3] - r[1];
        int blockH = fit.lines().size() * fit.lineHeight();
        int baseline = r[1] + Math.max(0, (boxH - blockH) / 2) + fm.getAscent();

        // 复杂底图上加半透明衬底，保证译文可读
        if (box.needsContrastBoost()) {
            g.setColor(new Color(0, 0, 0, 90));
            g.fillRoundRect(r[0], r[1], boxW, boxH, 6, 6);
        }

        for (int i = 0; i < fit.lines().size(); i++) {
            String line = fit.lines().get(i);
            int lw = fm.stringWidth(line);
            int x = switch (box.align() == null ? "LEFT" : box.align().toUpperCase(Locale.ROOT)) {
                case "CENTER" -> r[0] + (boxW - lw) / 2;
                case "RIGHT"  -> r[2] - lw;
                default       -> r[0];
            };
            int y = baseline + i * fit.lineHeight();
            // 细描边，避免译文压在同色背景上糊掉
            g.setColor(color.equals(Color.WHITE) ? new Color(0, 0, 0, 120) : new Color(255, 255, 255, 120));
            g.drawString(line, x - 1, y);
            g.setColor(color);
            g.drawString(line, x, y);
        }
    }

    private Color parseColor(String hex) {
        try { return Color.decode(hex); }
        catch (Exception e) { return new Color(0x22, 0x22, 0x22); }
    }

    /** 字体缺失时回退 SansSerif；生产镜像必须预装 Noto CJK / Cyrillic / KR / JP 字形。 */
    private String resolveFont(String preferred) {
        Set<String> available = new HashSet<>(Arrays.asList(
                GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames()));
        return available.contains(preferred) ? preferred : "SansSerif";
    }

    // ---------------------------------------------------------------- 编码

    private byte[] encode(BufferedImage img, String ext) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        if ("jpg".equalsIgnoreCase(ext) || "jpeg".equalsIgnoreCase(ext)) {
            // JPEG 不支持 alpha，先合成到白底避免黑块
            BufferedImage rgb = new BufferedImage(img.getWidth(), img.getHeight(),
                    BufferedImage.TYPE_INT_RGB);
            Graphics2D g = rgb.createGraphics();
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, rgb.getWidth(), rgb.getHeight());
            g.drawImage(img, 0, 0, null);
            g.dispose();
            ImageIO.write(rgb, "jpg", bos);   // 生产用 ImageWriter 设 quality=0.92
        } else {
            // webp 写出需额外 ImageIO SPI；未安装时统一回退 png，不静默丢图
            ImageIO.write(img, "png", bos);
        }
        return bos.toByteArray();
    }
}
