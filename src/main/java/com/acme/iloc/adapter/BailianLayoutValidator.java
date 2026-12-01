package com.acme.iloc.adapter;

import com.acme.iloc.model.Models.BgType;
import com.acme.iloc.model.Models.ImageLayout;
import com.acme.iloc.model.Models.TextBox;

import java.util.ArrayList;
import java.util.List;

/**
 * 百炼 Qwen-VL 版面结果的坐标系校验与归一化。
 *
 * 存在的理由（实测与官方文档冲突，见 docs/阿里百炼对接确认与落地方案.md）：
 *  - Qwen3-VL 文档声明 bbox_2d 是 0–1000 归一化；Qwen2.5-VL 是绝对像素。
 *  - 百炼上有实测报告 Qwen3-VL 返回 >1000 的值，坐标基准是「模型内部缩放/patch 对齐后
 *    的图像」而非原图，大图触发缩放后漂移明显。
 *
 * 对策：调用前主动把图片规整到不触发内部缩放的尺寸（28 对齐、不超过 maxPixels），
 * 拿到结果后一律强制归一到 0–1000，再做范围/几何/自洽性校验，不合格直接拒绝，
 * 绝不带着错误坐标进重绘。
 */
public final class BailianLayoutValidator {
    private BailianLayoutValidator() {}

    /** AUTO = 按数值范围自动判定（出现 >1000 视为像素坐标），推荐始终用 AUTO。 */
    public enum CoordSystem { AUTO, NORM1000, PIXEL }

    public static class LayoutValidationException extends RuntimeException {
        public LayoutValidationException(String m) { super(m); }
    }

    /** Qwen-VL 的视觉 patch 对齐单位。传入尺寸按 28 对齐可显著降低内部 resize 漂移。 */
    public static final int PATCH = 28;
    public static final int DEFAULT_MAX_PIXELS = 1024 * 1024;

    public record FitSize(int width, int height, double scale) {}

    /** 送入模型前的尺寸规整：等比缩小到 maxPixels 内，并按 28 对齐。 */
    public static FitSize fitInputSize(int w, int h, int maxPixels) {
        long pixels = (long) w * h;
        double s = pixels > maxPixels ? Math.sqrt((double) maxPixels / pixels) : 1.0;
        int nw = align(Math.max(PATCH, (int) Math.round(w * s)));
        int nh = align(Math.max(PATCH, (int) Math.round(h * s)));
        return new FitSize(nw, nh, s);
    }

    private static int align(int v) {
        return Math.max(PATCH, Math.round(v / (float) PATCH) * PATCH);
    }

    /**
     * @param modelW / modelH 实际传给模型的图片尺寸（fitInputSize 的结果），不是原图尺寸
     * @param declared 模型提示词里声明的坐标系；传 AUTO 时按数值自动判定
     */
    public static ImageLayout validate(ImageLayout raw, int modelW, int modelH,
                                       CoordSystem declared) {
        if (raw == null) throw new LayoutValidationException("empty layout");
        if (modelW <= 0 || modelH <= 0) throw new LayoutValidationException("bad model image size");

        List<TextBox> boxes = raw.boxes() == null ? List.of() : raw.boxes();
        if (!raw.containsChinese() && !boxes.isEmpty()) {
            // 模型自相矛盾：判定无中文却给了文字框，按「无中文」处理，避免误擦除
            boxes = List.of();
        }
        if (raw.containsChinese() && boxes.isEmpty()) {
            throw new LayoutValidationException("containsChinese=true but no boxes");
        }

        List<TextBox> out = new ArrayList<>();
        for (TextBox b : boxes) {
            double[] v = b.bbox();
            if (v == null || v.length != 4) {
                throw new LayoutValidationException("box " + b.id() + " bad bbox");
            }
            CoordSystem sys = (declared == null || declared == CoordSystem.AUTO)
                    ? detect(v) : declared;
            double[] n = sys == CoordSystem.PIXEL
                    ? new double[]{v[0] / modelW * 1000, v[1] / modelH * 1000,
                                  v[2] / modelW * 1000, v[3] / modelH * 1000}
                    : new double[]{v[0], v[1], v[2], v[3]};

            for (int i = 0; i < 4; i++) {
                if (!Double.isFinite(n[i]) || n[i] < 0 || n[i] > 1000) {
                    throw new LayoutValidationException(
                            "box " + b.id() + " bbox out of 0-1000 after normalize: " + n[i]
                                    + " (declared=" + sys + ", modelSize=" + modelW + "x" + modelH + ")");
                }
            }
            if (n[2] <= n[0] || n[3] <= n[1]) {
                throw new LayoutValidationException("box " + b.id() + " inverted bbox");
            }
            // 极小的框多半是模型幻觉，交给人工而不是拿去擦图
            if ((n[2] - n[0]) * (n[3] - n[1]) < 4) {
                throw new LayoutValidationException("box " + b.id() + " suspiciously tiny bbox");
            }

            out.add(new TextBox(b.id(), n, b.text(),
                    b.bgType() == null ? BgType.COMPLEX : b.bgType(),
                    b.textColorHex(), b.align(), b.fontSizePx(),
                    b.erasureSafe(), b.compliance(), b.ocrConfidence(),
                    b.needsContrastBoost()));
        }

        // 置信度不足时不静默放行（编排层会据此转 NEEDS_REVIEW）
        return new ImageLayout(raw.imageId(), raw.containsChinese(), raw.confidence(),
                raw.imageDesc(), out);
    }

    /** 出现 >1000 的值说明模型实际给的是像素坐标，按像素处理并记日志。 */
    private static CoordSystem detect(double[] v) {
        for (double x : v) if (x > 1000) return CoordSystem.PIXEL;
        return CoordSystem.NORM1000;
    }
}
