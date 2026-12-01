package com.acme.iloc.review;

import org.apache.ibatis.annotations.Mapper;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * 人工复核台 MyBatis 装配（2026-12-01 起默认启用，不再需要手工添加这个类）。
 *
 * annotationClass = Mapper.class 是必须的：com.acme.iloc.review 包里还有 ReviewSink 接口，
 * 不加过滤的 @MapperScan 会把 ReviewSink 也注册成 Mapper 代理，与 InMemoryReviewSink /
 * DbReviewSink 抢同一个 bean 类型，导致 Spring 启动时注入歧义。
 *
 * 数据源来自 application.yml 的 spring.datasource.*（全部走 ILOC_DB_* 环境变量），
 * mapper XML 由 mybatis.mapper-locations 加载；表结构见 db/review_schema.sql，需先执行 DDL。
 */
@Configuration
@EnableTransactionManagement
@MapperScan(basePackages = "com.acme.iloc.review", annotationClass = Mapper.class)
public class ReviewMyBatisConfig {
}
