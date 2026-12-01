package com.acme.iloc.config;

import com.acme.iloc.review.InMemoryReviewSink;
import com.acme.iloc.review.ReviewSink;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.junit.jupiter.api.Assertions.*;

/** 本地排障开关：ILOC_REVIEW_STORE=memory 时仍能退回内存实现，不写库。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"spring.profiles.active=mock", "iloc.review.store=memory"})
class MemoryFallbackTest {

    @Autowired ReviewSink reviewSink;

    @Test
    void memoryIsStillAvailableAsFallback() {
        assertInstanceOf(InMemoryReviewSink.class, reviewSink);
        assertEquals("memory", reviewSink.storeType());
    }
}
