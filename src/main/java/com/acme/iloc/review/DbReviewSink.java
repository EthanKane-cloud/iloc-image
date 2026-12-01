package com.acme.iloc.review;

import com.acme.iloc.review.ReviewRows.ComplianceHitRow;
import com.acme.iloc.review.ReviewRows.ReviewQuery;
import com.acme.iloc.review.ReviewRows.ReviewTaskRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

/**
 * DB 版复核出口（2026-12-01 起为默认实现）：iloc.review.store=db 时启用。
 *
 * 依赖与装配已经进主构建，不再需要 -Preview 或手工添加 @MapperScan：
 *   pom.xml                        mybatis-spring-boot-starter 3.0.4 + mysql-connector-j
 *   application.yml                spring.datasource.* / mybatis.mapper-locations
 *   ReviewMyBatisConfig.java       @MapperScan(annotationClass = Mapper.class)
 * 上线前唯一前置动作：执行 src/main/resources/db/review_schema.sql。
 *
 * 连接信息全部来自 ILOC_DB_* 环境变量；DDL 未执行或 DB 不可达时，
 * 编排层 recordReview() 已 catch 并只记 warning，主链路不受影响；
 * 查询端点由 Controller 转成 503，让「看不了复核台」显式暴露而不是返回空数组骗人。
 */
@Service
@ConditionalOnProperty(name = "iloc.review.store", havingValue = "db", matchIfMissing = true)
public class DbReviewSink implements ReviewSink {

    private static final Logger log = LoggerFactory.getLogger(DbReviewSink.class);

    private final ReviewMapper mapper;

    public DbReviewSink(ReviewMapper mapper) { this.mapper = mapper; }

    /** 主记录 + 打标明细必须同成功同失败，否则会出现「有复核任务但没有命中依据」。 */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void record(ReviewRecord record) {
        if (record == null) return;
        mapper.insertReviewTask(ReviewTaskRow.from(record));
        for (var h : record.complianceHits()) {
            mapper.insertComplianceHit(ComplianceHitRow.from(record, h));
        }
    }

    @Override
    public List<ReviewRecord> list(int limit) {
        List<ReviewTaskRow> rows = mapper.selectRecent(new ReviewQuery(null, null, null, limit));
        log.debug("review list from db: {} rows", rows.size());
        List<ReviewRecord> out = new ArrayList<>(rows.size());
        for (ReviewTaskRow row : rows) {
            List<ComplianceHitRow> hitRows = mapper.selectHitsByTask(
                    new ReviewQuery(null, null, row.taskId, 200));
            out.add(new ReviewRecord(row.taskId, row.productId, row.imageId, row.lang,
                    row.status, row.stage, row.reason, row.queue, row.originalUrl,
                    row.renderedUrl, hitRows.stream().map(ComplianceHitRow::toHit).toList(),
                    row.createdAt, row.rulesVersion));
        }
        return List.copyOf(out);
    }

    @Override
    public String storeType() { return "db"; }
}
