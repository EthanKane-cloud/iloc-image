package com.acme.iloc.demo;

import com.acme.iloc.model.Models.ProductImage;
import com.acme.iloc.parse.ProductPayloadParser.ParsedPayload;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.util.*;
import java.util.List;   // 显式导入，避免 java.awt.List 与 java.util.List 的歧义

/**
 * 验证案例的「原数据」：用 Java AWT 现场生成一张含中文的商品主图，不依赖任何外部图片、OSS 或网络。
 *
 * 图上有两处中文，位置与 ScriptedChatModel 返回的归一化 bbox 严格对应：
 *   b1 [60,70,430,150]  → 900x600 下像素 (54,42)-(387,90)   「限时直降」
 *   b2 [60,190,430,250] → 900x600 下像素 (54,114)-(387,150)  「包邮」
 *
 * 文字区是纯白底，所以 eraseSolid 的外环中位数填充能干净擦掉；右侧灰色块模拟商品主体，
 * 用来肉眼确认「重绘没有改到主体」。生产真实商品图远比这复杂，这正是 POC 要测的部分。
 */
public final class DemoFixtures {
    private DemoFixtures() {}

    public static final String PRODUCT_ID = "SKU-10086";
    public static final String IMAGE_ID = "demo_main";
    public static final int W = 900, H = 600;

    /** 商品 JSON 等价物：绕过 URL 下载，直接交出已解析的 ParsedPayload。 */
    public static ParsedPayload payload() {
        try {
            byte[] png = render();
            ProductImage img = new ProductImage(
                    IMAGE_ID, "https://cdn.example.com/demo/SKU-10086/main.png", "MAIN", 0,
                    png, sha256(png), W, H, "image/png", "png");
            Map<String, String> attrs = new LinkedHashMap<>();
            attrs.put("title", "Acme 无线耳机");
            attrs.put("brand", "Acme");
            attrs.put("site", "global");
            return new ParsedPayload(PRODUCT_ID, attrs, List.of(img), List.of());
        } catch (Exception e) {
            throw new IllegalStateException("cannot build demo fixture", e);
        }
    }

    private static byte[] render() throws Exception {
        BufferedImage img = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

        g.setColor(Color.WHITE);
        g.fillRect(0, 0, W, H);

        // 顶部品牌条（不落在任何文字框内，不会干扰外环采样）
        g.setColor(new Color(0x1F, 0x2D, 0x3D));
        g.fillRect(0, 0, W, 8);

        // 右侧商品主体占位：验证重绘不越界改到主体
        g.setColor(new Color(0xE6, 0xEA, 0xEF));
        g.fillRoundRect(500, 180, 340, 340, 28, 28);
        g.setColor(new Color(0xB8, 0xC2, 0xCE));
        g.fillOval(590, 250, 160, 160);
        g.setColor(new Color(0x8A, 0x97, 0xA8));
        g.fillRoundRect(540, 470, 260, 16, 8, 8);

        // b1：红色促销主标题，基线落在框内
        g.setFont(cjkFont(Font.PLAIN, 44));
        g.setColor(new Color(0xB2, 0x22, 0x22));
        g.drawString("限时直降", 58, 82);

        // b2：深灰副标题
        g.setFont(cjkFont(Font.PLAIN, 36));
        g.setColor(new Color(0x33, 0x33, 0x33));
        g.drawString("包邮", 58, 146);

        // 纯英文装饰（不算中文，动作① 不应把它当框）
        g.setFont(new Font("SansSerif", Font.PLAIN, 18));
        g.setColor(new Color(0x77, 0x88, 0x99));
        g.drawString("Acme  |  model X1  |  1 year warranty", 58, 560);

        g.dispose();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", bos);
        return bos.toByteArray();
    }

    /** macOS 有 PingFang SC；其他平台回退到能显示 CJK 的 SansSerif。 */
    private static Font cjkFont(int style, int size) {
        Set<String> names = new HashSet<>(Arrays.asList(
                GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames()));
        String family = names.contains("PingFang SC") ? "PingFang SC"
                : names.contains("Heiti SC") ? "Heiti SC"
                : names.contains("Microsoft YaHei") ? "Microsoft YaHei" : "SansSerif";
        return new Font(family, style, size);
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
