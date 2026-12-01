package com.acme.iloc.review;

import com.acme.iloc.review.ReviewRows.ReviewTaskRow;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * ImageStatus → 复核台工作流状态的映射。
 * 这是 DB 存储能否被 selectPending 捞到的关键：写库时若不映射成 PENDING，
 * 队列永远为空，人工复核台看起来「没有待办」。
 */
class ReviewRowsMappingTest {

    private static final long NOW = 1_768_000_000_000L;
    private static final long HOUR = 3_600_000L;

    private static ReviewRecord rec(String status, String queue) {
        return new ReviewRecord("T-1", "SKU-1", "im_0", "en", status, "GATE",
                "命中规则", queue, "https://cdn.example.com/a.png", null,
                List.of(), NOW, "compliance-v1");
    }

    @Test
    void blockedGoesToLegalPendingWith24hSla() {
        ReviewTaskRow row = ReviewTaskRow.from(rec("BLOCKED", "LEGAL"));
        assertEquals("PENDING", row.status);
        assertEquals("HIGH", row.riskLevel);
        assertEquals(NOW + 24 * HOUR, row.slaDueAt);
        assertTrue(row.reason.startsWith("[BLOCKED]"));
    }

    @Test
    void needsReviewGoesToOpsPendingWith48hSla() {
        ReviewTaskRow row = ReviewTaskRow.from(rec("NEEDS_REVIEW", "OPS"));
        assertEquals("PENDING", row.status);
        assertEquals("NORMAL", row.riskLevel);
        assertEquals(NOW + 48 * HOUR, row.slaDueAt);
    }

    @Test
    void untouchedIsArchivedOnlyAndHasNoSla() {
        ReviewTaskRow row = ReviewTaskRow.from(rec("UNTOUCHED", "NONE"));
        assertEquals("ARCHIVED", row.status);
        assertEquals("LOW", row.riskLevel);
        assertNull(row.slaDueAt);
        assertTrue(row.reason.startsWith("[UNTOUCHED]"));
    }

    @Test
    void skippedIsArchivedToo() {
        assertEquals("ARCHIVED", ReviewTaskRow.from(rec("SKIPPED", "NONE")).status);
        assertEquals("PENDING", ReviewTaskRow.from(rec("DEGRADED", "OPS")).status);
        assertEquals("PENDING", ReviewTaskRow.from(rec("FAILED", "OPS")).status);
    }
}
