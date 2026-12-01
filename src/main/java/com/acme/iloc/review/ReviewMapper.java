package com.acme.iloc.review;

import com.acme.iloc.review.ReviewRows.ComplianceHitRow;
import com.acme.iloc.review.ReviewRows.ReviewActionRow;
import com.acme.iloc.review.ReviewRows.ReviewQuery;
import com.acme.iloc.review.ReviewRows.ReviewTaskRow;
import org.apache.ibatis.annotations.Mapper;

import java.util.List;

/**
 * 人工复核台 Mapper。2026-12-01 起 DB 为默认存储，MyBatis 依赖进主构建，
 * 由 ReviewMyBatisConfig 的 @MapperScan(annotationClass = Mapper.class) 注册代理 bean。
 * 只标 @Mapper 的接口会被扫描，避免同包的 ReviewSink 被误注册成 Mapper。
 * SQL 见 resources/mapper/ReviewMapper.xml。
 */
@Mapper
public interface ReviewMapper {

    int insertReviewTask(ReviewTaskRow row);

    int insertComplianceHit(ComplianceHitRow row);

    /** 复核台列表：按 created_at 倒序。 */
    List<ReviewTaskRow> selectRecent(ReviewQuery query);

    /** 队列拉取：MySQL 8 用 FOR UPDATE SKIP LOCKED，避免多实例抢同一条。 */
    List<ReviewTaskRow> selectPending(ReviewQuery query);

    List<ComplianceHitRow> selectHitsByTask(ReviewQuery query);

    /** 审批 CAS：影响行数 0 表示版本已被别人改过，前端提示刷新。 */
    int approveWithCas(ReviewActionRow action);

    /** 同时写操作审计，与审批在同一事务里。 */
    int insertAction(ReviewActionRow action);

    int countPending(ReviewQuery query);

    /** 超时未处理：SLA 升级与告警用。 */
    List<ReviewTaskRow> selectOverdue(ReviewQuery query);
}
