package com.acme.iloc.model;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 全链路数据结构。概要阶段用 static nested record 聚合在一个文件里，
 * 生产可按需拆成独立文件（Java 要求每个 public 顶层类型单独文件）。
 */
public final class Models {
    private Models() {}

    /** 目标语种：膨胀系数驱动字号自适应，convertOnly 标识「简→繁」不是翻译。 */
    public enum Lang {
        EN("en",     1.25, "Noto Sans",     true,  false),
        RU("ru",     1.45, "Noto Sans",     true,  false),
        KO("ko",     0.95, "Noto Sans KR",  false, false),
        JA("ja",     0.90, "Noto Sans JP",  false, false),
        ZH_TW("zh-TW", 1.00, "Noto Sans TC", false, true);

        public final String code;
        /** 相对中文的字符宽度/长度膨胀系数，用于预估是否溢出 */
        public final double expansion;
        public final String fontFamily;
        /** true = 按空格/连字符断词；false = 按字符断行 */
        public final boolean wordWrap;
        /** true = 只做简→繁 + 词表本地化，不调用翻译模型 */
        public final boolean convertOnly;

        Lang(String code, double expansion, String fontFamily, boolean wordWrap, boolean convertOnly) {
            this.code = code;
            this.expansion = expansion;
            this.fontFamily = fontFamily;
            this.wordWrap = wordWrap;
            this.convertOnly = convertOnly;
        }

        public static Lang of(String code) {
            return Arrays.stream(values())
                    .filter(l -> l.code.equalsIgnoreCase(code))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("unsupported lang: " + code));
        }
    }

    public enum BgType { SOLID, GRADIENT, TEXTURE, COMPLEX }

    public enum TaskStatus {
        DONE, DONE_WITH_WARNINGS, FAILED, NEEDS_REVIEW, DEGRADED
    }

    /**
     * SKIPPED     无中文，原图直接复用
     * UNTOUCHED   中文压在商品主体/Logo/复杂花纹上，按业务口径「不处理」，原图直接复用
     * BLOCKED     命中非法文字清单，禁止翻译/重绘，整图拦截并打标交运营判断
     * NEEDS_REVIEW 模型/质检不确定或渲染失败，进普通复核队列
     */
    public enum ImageStatus {
        SKIPPED, UNTOUCHED, BLOCKED, REDRAWN, NEEDS_REVIEW, DEGRADED, FAILED
    }

    /** 归一化后的商品图片。bytes 不进 LLM 上下文，只通过 ImageStore 按 imageId 取。 */
    public record ProductImage(
            String imageId, String url, String role, int order,
            byte[] bytes, String sha256, int width, int height, String mime, String ext) {}

    /** bbox 为 0-1000 归一化坐标 [x1,y1,x2,y2]，避免模型对像素尺寸估计偏差。 */
    public record TextBox(
            String id, double[] bbox, String text, BgType bgType,
            String textColorHex, String align, int fontSizePx,
            boolean erasureSafe, boolean compliance, double ocrConfidence,
            boolean needsContrastBoost) {

        public int[] toPixels(int w, int h, int padding) {
            int x1 = Math.max(0, (int) Math.round(bbox[0] / 1000.0 * w) - padding);
            int y1 = Math.max(0, (int) Math.round(bbox[1] / 1000.0 * h) - padding);
            int x2 = Math.min(w, (int) Math.round(bbox[2] / 1000.0 * w) + padding);
            int y2 = Math.min(h, (int) Math.round(bbox[3] / 1000.0 * h) + padding);
            return new int[]{x1, y1, Math.max(x1 + 1, x2), Math.max(y1 + 1, y2)};
        }
    }

    /** 动作① 的产物，同时供动作② 使用。语言无关，可跨 5 语种缓存。 */
    public record ImageLayout(
            String imageId, boolean containsChinese, double confidence,
            String imageDesc, List<TextBox> boxes) {}

    public record TranslatedBox(
            String boxId, String text, List<String> lines,
            int fontSizePx, String fontFamily) {}

    public record Translation(
            String lang, String glossaryVersion, List<TranslatedBox> boxes) {}

    public record QcResult(
            double score, boolean residualChinese, boolean overflow,
            boolean occlusion, List<String> issues) {}

    public record RenderedImage(
            String imageId, String lang, String objectKey, String url,
            QcResult qc, ImageStatus status) {}

    /**
     * 非法文字拦截打标：给运营判断用，不与模型输出混在一起。
     * source=RULE 表示命中本地规则清单，MODEL 表示模型 compliance 标记（默认关闭）。
     */
    public record ComplianceHit(
            String imageId, String boxId, String text, String ruleId, String category,
            String matchedTerm, String action, String reason, String suggestion,
            String basis, String source, String rulesVersion) {}

    /**
     * complianceHits 为本次任务全部打标明细（跨图片汇总）；无命中时为空数组。
     */
    public record PipelineResult(
            String taskId, String productId, TaskStatus status,
            List<RenderedImage> images, List<String> warnings,
            Map<String, Object> cost, List<ComplianceHit> complianceHits) {}

    /** 兼容旧调用方的构造入口，打标列表默认为空。 */
    public static PipelineResult withoutHits(
            String taskId, String productId, TaskStatus status,
            List<RenderedImage> images, List<String> warnings, Map<String, Object> cost) {
        return new PipelineResult(taskId, productId, status, images, warnings, cost, List.of());
    }

    /** 图片二进制与成品对象的抽象，屏蔽 OSS / S3 / CDN / 本地磁盘差异。 */
    public interface ImageStore {
        void putSource(String imageId, byte[] bytes, String mime);
        byte[] getSource(String imageId);
        String getMime(String imageId);
        String publish(String objectKey, byte[] bytes, String mime);
        byte[] fetch(String objectKey);

        /**
         * 成品对外可访问地址。OSS/S3 实现返回真实 CDN URL；本地实现返回 file:// 绝对路径。
         * 默认占位地址只用于「尚未接入对象存储」的场景，别把它当真实地址用。
         */
        default String urlFor(String objectKey) {
            return "https://cdn.example.com/" + objectKey;
        }
    }

    /** 幂等键：任一版本变更都会自动触发重算，不会新旧结果混用。 */
    public static String idempotencyKey(String sha256, Lang lang, String versions) {
        return String.join(":", sha256, lang.code, versions).toLowerCase(Locale.ROOT);
    }
}
