package com.acme.iloc.review;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * 排障备选：进程内环形队列，只保留最近 2000 条，服务重启即丢。
 * 2026-12-01 起默认改为 DB 存储；只有显式 ILOC_REVIEW_STORE=memory 时才装配本实现。
 */
@Component
@ConditionalOnProperty(name = "iloc.review.store", havingValue = "memory")
public class InMemoryReviewSink implements ReviewSink {

    private static final int MAX = 2000;
    private final ConcurrentLinkedDeque<ReviewRecord> records = new ConcurrentLinkedDeque<>();

    @Override
    public void record(ReviewRecord record) {
        if (record == null) return;
        records.addFirst(record);
        while (records.size() > MAX) records.pollLast();
    }

    @Override
    public List<ReviewRecord> list(int limit) {
        int n = Math.max(1, Math.min(limit, MAX));
        List<ReviewRecord> out = new ArrayList<>(n);
        for (ReviewRecord r : records) {
            if (out.size() >= n) break;
            out.add(r);
        }
        return List.copyOf(out);
    }

    @Override
    public String storeType() { return "memory"; }

    public int size() { return records.size(); }
}
