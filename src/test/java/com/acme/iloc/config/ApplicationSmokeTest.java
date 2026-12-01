package com.acme.iloc.config;

import com.acme.iloc.compliance.ComplianceInterceptor;
import com.acme.iloc.review.DbReviewSink;
import com.acme.iloc.review.ReviewMapper;
import com.acme.iloc.review.ReviewSink;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证真实 Spring 上下文：合规模块能读规则、复核台默认走 DB、MyBatis 装配完整、
 * 数据源占位符按预期解析，且不把任何凭据硬编码进配置。
 *
 * 刻意不连真实 MySQL：Hikari initialization-fail-timeout=-1，启动阶段不取连接，
 * 因此本机没建库也能验证「装配是否正确」，DDL 由使用方自行执行。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "spring.profiles.active=mock")
class ApplicationSmokeTest {

    @Autowired ComplianceInterceptor compliance;
    @Autowired ReviewSink reviewSink;
    @Autowired ReviewMapper reviewMapper;
    @Autowired SqlSessionFactory sqlSessionFactory;
    @Autowired Environment env;

    @Test
    void complianceRulesAreLoaded() {
        assertTrue(compliance.isEnabled());
        assertEquals("compliance-v1", compliance.version());
        assertTrue(compliance.ruleCount() >= 4, "默认规则清单至少 4 条启用规则");
        assertFalse(compliance.isUseModelFlag());
    }

    @Test
    void reviewStoreDefaultsToMyBatisDb() {
        assertInstanceOf(DbReviewSink.class, reviewSink);
        assertEquals("db", reviewSink.storeType());
        assertNotNull(reviewMapper, "@MapperScan 必须注册 ReviewMapper 代理 bean");
    }

    @Test
    void mapperXmlStatementsAreAllRegistered() {
        var cfg = sqlSessionFactory.getConfiguration();
        for (String id : new String[]{
                "insertReviewTask", "insertComplianceHit", "selectRecent", "selectPending",
                "selectHitsByTask", "approveWithCas", "insertAction", "countPending", "selectOverdue"}) {
            assertTrue(cfg.hasStatement("com.acme.iloc.review.ReviewMapper." + id),
                    "缺少 Mapper statement: " + id);
        }
        assertTrue(cfg.isMapUnderscoreToCamelCase(), "task_id → taskId 映射必须开启");
    }

    @Test
    void datasourceIsConfiguredWithoutHardcodedSecrets() {
        String url = env.getProperty("spring.datasource.url");
        assertNotNull(url);
        assertTrue(url.startsWith("jdbc:mysql://127.0.0.1:3306/iloc_review"),
                "嵌套占位符应正确拼出默认连接串，实际: " + url);
        assertTrue(url.contains("characterEncoding=utf8"));
        assertEquals("admin", env.getProperty("spring.datasource.username"),
                "本机 MySQL 使用 admin 空密码账号；云端由 ILOC_DB_USER 覆盖");
        assertEquals("", env.getProperty("spring.datasource.password"),
                "默认密码必须为空，真实密码只能由 ILOC_DB_PASSWORD 注入");
        assertEquals("classpath:mapper/*.xml", env.getProperty("mybatis.mapper-locations"));
        assertEquals("0", env.getProperty("spring.datasource.hikari.minimum-idle"),
                "DB 不可达时不能预热连接，否则会持续刷连接失败堆栈");
        assertEquals("false", env.getProperty("management.health.db.enabled"),
                "DB 是旁路留痕，不该决定服务存活探针");
    }
}
