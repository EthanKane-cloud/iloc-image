package com.acme.iloc.review;

import com.acme.iloc.model.Models.ComplianceHit;

/**
 * MyBatis 持久化对象与查询参数。
 *
 * 刻意写成「public 字段 + 无参构造」的普通 JavaBean：不 import 任何 mybatis 类型，
 * 因此工程默认构建不需要 MyBatis 依赖；启用 review profile 后由
 * map-underscore-to-camel-case=true 完成 task_id → taskId 的自动映射。
 */
public final class ReviewRows {

    private ReviewRows() {}

    public static class ReviewTaskRow {
        public String taskId;
        public String productId;
        public String imageId;
        public String lang;
        public String status;
        public String stage;
        public String reason;
        public String queue;
        public String originalUrl;
        public String renderedUrl;
        public String rulesVersion;
        public String riskLevel;
        /** 可空：仅留档记录不进队列，没有 SLA。 */
        public Long slaDueAt;
        public long createdAt;
        public int version = 1;

        private static final long HOUR = 3_600_000L;

        /**
         * ImageStatus（业务终态）→ 复核台工作流状态。
         * 设计文档 §3：BLOCKED / NEEDS_REVIEW / DEGRADED / FAILED 进 PENDING 队列，
         * UNTOUCHED / SKIPPED 只留档走 ARCHIVED。
         * 若不映射，selectPending 的 WHERE status='PENDING' 永远查不到任何记录。
         */
        private static String workflowStatus(String imageStatus) {
            if (imageStatus == null) return "PENDING";
            return switch (imageStatus) {
                case "UNTOUCHED", "SKIPPED", "REDRAWN" -> "ARCHIVED";
                default -> "PENDING";
            };
        }

        private static String riskLevel(String imageStatus) {
            if ("BLOCKED".equals(imageStatus) || "FAILED".equals(imageStatus)) return "HIGH";
            if ("UNTOUCHED".equals(imageStatus)) return "LOW";
            return "NORMAL";
        }

        private static Long slaDueAt(ReviewRecord r, String workflowStatus) {
            if ("ARCHIVED".equals(workflowStatus) || "NONE".equals(r.queue())) return null;
            long hours = "LEGAL".equals(r.queue()) ? 24L : 48L;
            return r.createdAt() + hours * HOUR;
        }

        public static ReviewTaskRow from(ReviewRecord r) {
            ReviewTaskRow x = new ReviewTaskRow();
            x.taskId = r.taskId();
            x.productId = r.productId();
            x.imageId = r.imageId();
            x.lang = r.lang();
            x.status = workflowStatus(r.status());
            x.stage = r.stage();
            // 原始 ImageStatus 放进 reason 前缀，复核台不用反查也能看出是哪种拦截
            x.reason = "[" + r.status() + "] " + (r.reason() == null ? "" : r.reason());
            x.queue = r.queue();
            x.originalUrl = r.originalUrl();
            x.renderedUrl = r.renderedUrl();
            x.rulesVersion = r.rulesVersion();
            x.riskLevel = riskLevel(r.status());
            x.slaDueAt = slaDueAt(r, x.status);
            x.createdAt = r.createdAt();
            return x;
        }

        public ReviewRecord toRecord() {
            return new ReviewRecord(taskId, productId, imageId, lang, status, stage, reason,
                    queue, originalUrl, renderedUrl, java.util.List.of(), createdAt, rulesVersion);
        }
    }

    public static class ComplianceHitRow {
        public String taskId;
        public String imageId;
        public String boxId;
        public String text;
        public String ruleId;
        public String category;
        public String matchedTerm;
        public String action;
        public String reason;
        public String suggestion;
        public String basis;
        public String source;
        public String rulesVersion;
        public long createdAt;

        public static ComplianceHitRow from(ReviewRecord r, ComplianceHit h) {
            ComplianceHitRow x = new ComplianceHitRow();
            x.taskId = r.taskId();
            x.imageId = h.imageId();
            x.boxId = h.boxId();
            x.text = h.text();
            x.ruleId = h.ruleId();
            x.category = h.category();
            x.matchedTerm = h.matchedTerm();
            x.action = h.action();
            x.reason = h.reason();
            x.suggestion = h.suggestion();
            x.basis = h.basis();
            x.source = h.source();
            x.rulesVersion = h.rulesVersion();
            x.createdAt = r.createdAt();
            return x;
        }

        public ComplianceHit toHit() {
            return new ComplianceHit(imageId, boxId, text, ruleId, category, matchedTerm,
                    action, reason, suggestion, basis, source, rulesVersion);
        }
    }

    /** 单对象入参，避免 MyBatis 多参数需要 @Param 注解（默认构建不依赖 mybatis）。 */
    public static class ReviewQuery {
        public String queue;
        public String status;
        public String taskId;
        public int limit = 50;
        /** 毫秒时间戳上界：selectOverdue 取 created_at < before 的积压记录。 */
        public long before;

        public ReviewQuery() {}
        public ReviewQuery(String queue, String status, String taskId, int limit) {
            this.queue = queue;
            this.status = status;
            this.taskId = taskId;
            this.limit = limit;
        }
    }

    /** 审批动作：expectedVersion 用于 CAS，防止两个运营同时改同一条记录。 */
    public static class ReviewActionRow {
        public String taskId;
        public String imageId;
        public String lang;
        public String fromStatus;
        public String toStatus;
        public String operator;
        public String role;
        public String comment;
        public int expectedVersion;
        public long createdAt;
    }
}
