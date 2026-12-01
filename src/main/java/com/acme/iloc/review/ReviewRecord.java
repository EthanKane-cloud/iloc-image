package com.acme.iloc.review;

import com.acme.iloc.model.Models.ComplianceHit;

import java.util.List;

/**
 * 一条需要人工承接/留档的记录。编排层在拦截、不处理、转复核时生成，
 * 由 ReviewSink 落地：默认 DbReviewSink 写 MySQL（MyBatis）；显式
 * ILOC_REVIEW_STORE=memory 时才退回进程内实现，仅用于本地排障。
 *
 * queue：LEGAL（合规/法务）、OPS（运营/本地化）、NONE（仅留档，不进队列）。
 */
public record ReviewRecord(
        String taskId,
        String productId,
        String imageId,
        String lang,
        String status,
        String stage,
        String reason,
        String queue,
        String originalUrl,
        String renderedUrl,
        List<ComplianceHit> complianceHits,
        long createdAt,
        String rulesVersion) {

    public ReviewRecord {
        complianceHits = complianceHits == null ? List.of() : List.copyOf(complianceHits);
    }
}
