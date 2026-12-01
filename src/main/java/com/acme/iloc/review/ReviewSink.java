package com.acme.iloc.review;

import java.util.List;

/** 人工复核台的持久化出口。生产实现见 DbReviewSink + ReviewMapper.xml。 */
public interface ReviewSink {

    void record(ReviewRecord record);

    /** 最近记录，供本地联调与 GET /review/records 查看；DB 实现按 created_at 倒序。 */
    List<ReviewRecord> list(int limit);

    String storeType();
}
