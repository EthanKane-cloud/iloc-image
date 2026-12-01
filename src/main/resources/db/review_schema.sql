-- =============================================================================
-- iloc-image 人工复核台 · MySQL 8.0 DDL
-- 配套设计：docs/人工复核台设计方案_MyBatis.md
--
-- 字符集 utf8mb4（原文/译文含中文、西里尔、假名、谚文）；时间统一 BIGINT 毫秒时间戳，
-- 避免时区与 DATETIME 隐式转换问题；所有表不做物理删除，靠状态与归档表流转。
-- 执行前先建库（库名可自定义，但必须与启动时的 ILOC_DB_NAME / ILOC_DB_URL 一致）：
--   CREATE DATABASE iloc_review DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
-- 执行方式：
--   mysql -h <host> -P 3306 -u <user> -p <库名> < src/main/resources/db/review_schema.sql
-- 2026-12-01 起 DB 为默认存储（iloc.review.store=db），服务启动前必须先执行完本文件，
-- 否则复核留痕写入会报 Table doesn't exist；主链路不受影响，但 /review/records 会返回 503。
-- =============================================================================

-- 1. 主任务表：替换 LocalizationTrigger 里的 ConcurrentHashMap<String, TaskView>
CREATE TABLE IF NOT EXISTS iloc_task (
  task_id        VARCHAR(64)  NOT NULL COMMENT '任务ID，T/uuid 或 sync-/demo- 前缀',
  dedup_key      VARCHAR(128) NOT NULL COMMENT '业务幂等键',
  source         VARCHAR(32)  NOT NULL DEFAULT 'http' COMMENT 'http/mq/schedule/internal',
  status         VARCHAR(32)  NOT NULL COMMENT 'QUEUED/RUNNING/DONE/DONE_WITH_WARNINGS/FAILED/NEEDS_REVIEW/DEGRADED',
  product_id     VARCHAR(128) NULL,
  langs          VARCHAR(128) NULL COMMENT '逗号分隔，如 en,ru,ko,ja,zh-TW',
  redraw         TINYINT(1)   NOT NULL DEFAULT 1,
  result_json    JSON         NULL COMMENT '完整 PipelineResult，供查询端点回放',
  submitted_at   BIGINT       NOT NULL,
  finished_at    BIGINT       NULL,
  PRIMARY KEY (task_id),
  UNIQUE KEY uk_dedup (dedup_key),
  KEY idx_status_time (status, submitted_at),
  KEY idx_product (product_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='本地化主任务表';

-- 2. 幂等表：MQ 重复投递 / 上游重试直接命中，不再二次计费
CREATE TABLE IF NOT EXISTS iloc_dedup (
  dedup_key   VARCHAR(128) NOT NULL,
  task_id     VARCHAR(64)  NOT NULL,
  created_at  BIGINT       NOT NULL,
  expire_at   BIGINT       NULL COMMENT '可选 TTL，定期归档清理',
  PRIMARY KEY (dedup_key),
  KEY idx_expire (expire_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='触发幂等表';

-- 3. 复核任务主表：一条 = 一张图 × 一个语种（图级拦截时 lang=ALL）
CREATE TABLE IF NOT EXISTS iloc_review_task (
  id             BIGINT       NOT NULL AUTO_INCREMENT,
  task_id        VARCHAR(64)  NOT NULL,
  product_id     VARCHAR(128) NULL,
  image_id       VARCHAR(128) NOT NULL,
  lang           VARCHAR(16)  NOT NULL DEFAULT 'ALL',
  status         VARCHAR(32)  NOT NULL COMMENT 'PENDING/CLAIMED/APPROVED/REGENERATE/UPLOAD_FIX/REJECTED/EXPIRED/ARCHIVED；原始 ImageStatus 见 reason 前缀',
  stage          VARCHAR(32)  NOT NULL COMMENT 'GATE/COMPLIANCE/RENDER/QC/PUBLISH',
  reason         VARCHAR(512) NULL COMMENT '拦截原因，列表页直接展示',
  queue          VARCHAR(16)  NOT NULL DEFAULT 'OPS' COMMENT 'LEGAL/OPS/NONE',
  risk_level     VARCHAR(16)  NOT NULL DEFAULT 'NORMAL' COMMENT 'HIGH(非法文字)/NORMAL/LOW',
  original_url   VARCHAR(1024) NULL COMMENT '原图，永不覆盖',
  rendered_url   VARCHAR(1024) NULL COMMENT '自动成品（可能为空）',
  object_key     VARCHAR(512) NULL,
  layout_json    JSON         NULL COMMENT '版面 JSON，复核三件套之一',
  translated_json JSON        NULL COMMENT '译文 JSON，人工可直接改后重出图',
  rules_version  VARCHAR(64)  NULL COMMENT '命中时的规则清单版本',
  trace_id       VARCHAR(64)  NULL,
  version        INT          NOT NULL DEFAULT 1 COMMENT '乐观锁，CAS 审批',
  assignee       VARCHAR(64)  NULL,
  sla_due_at     BIGINT       NULL COMMENT '按队列 SLA 计算，超时升级',
  created_at     BIGINT       NOT NULL,
  updated_at     BIGINT       NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_task_image_lang (task_id, image_id, lang),
  KEY idx_queue_status_sla (queue, status, sla_due_at),
  KEY idx_status_time (status, created_at),
  KEY idx_product (product_id),
  KEY idx_trace (trace_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='人工复核任务表';

-- 4. 非法文字打标明细：一次命中一行，运营据此判断
CREATE TABLE IF NOT EXISTS iloc_compliance_hit (
  id             BIGINT       NOT NULL AUTO_INCREMENT,
  task_id        VARCHAR(64)  NOT NULL,
  image_id       VARCHAR(128) NOT NULL,
  box_id         VARCHAR(64)  NULL,
  text           VARCHAR(1024) NULL COMMENT '命中的中文原文',
  rule_id        VARCHAR(64)  NOT NULL,
  category       VARCHAR(128) NULL,
  matched_term   VARCHAR(256) NULL COMMENT '实际命中的词或 REGEX:xxx',
  action         VARCHAR(16)  NOT NULL DEFAULT 'BLOCK' COMMENT 'BLOCK/REVIEW，决定分派队列',
  reason         VARCHAR(512) NULL,
  suggestion     VARCHAR(512) NULL COMMENT '给运营的处置建议',
  basis          VARCHAR(512) NULL COMMENT '规则依据',
  source         VARCHAR(16)  NOT NULL DEFAULT 'RULE' COMMENT 'RULE/MODEL',
  rules_version  VARCHAR(64)  NULL,
  created_at     BIGINT       NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_hit (task_id, image_id, box_id, rule_id, matched_term),
  KEY idx_task (task_id),
  KEY idx_rule (rule_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='非法文字拦截打标明细';

-- 5. 复核产物引用：三栏对照（原图 / 自动成品 / 人工修图）与结构化 JSON
CREATE TABLE IF NOT EXISTS iloc_review_asset (
  id           BIGINT       NOT NULL AUTO_INCREMENT,
  task_id      VARCHAR(64)  NOT NULL,
  image_id     VARCHAR(128) NOT NULL,
  lang         VARCHAR(16)  NOT NULL DEFAULT 'ALL',
  kind         VARCHAR(32)  NOT NULL COMMENT 'ORIGINAL/AUTO_RENDERED/MANUAL_FIX/LAYOUT_JSON/TRANSLATION_JSON/PREVIEW',
  url          VARCHAR(1024) NULL,
  object_key   VARCHAR(512) NULL,
  meta_json    JSON         NULL,
  created_by   VARCHAR(64)  NULL,
  created_at   BIGINT       NOT NULL,
  PRIMARY KEY (id),
  KEY idx_task_kind (task_id, image_id, lang, kind)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='复核产物引用表';

-- 6. 操作审计：谁在什么时候把哪条记录改成了什么，合规举证要用
CREATE TABLE IF NOT EXISTS iloc_review_action (
  id             BIGINT       NOT NULL AUTO_INCREMENT,
  task_id        VARCHAR(64)  NOT NULL,
  image_id       VARCHAR(128) NOT NULL,
  lang           VARCHAR(16)  NOT NULL DEFAULT 'ALL',
  action         VARCHAR(32)  NOT NULL COMMENT 'CLAIM/APPROVE/REGENERATE/UPLOAD_FIX/REJECT/ESCALATE',
  from_status    VARCHAR(32)  NULL,
  to_status      VARCHAR(32)  NULL,
  operator       VARCHAR(64)  NOT NULL,
  operator_role  VARCHAR(32)  NULL COMMENT 'OPS/LEGAL/ADMIN',
  comment        VARCHAR(1024) NULL,
  payload_json   JSON         NULL COMMENT '人工修正的 bbox/译文/擦除区域',
  created_at     BIGINT       NOT NULL,
  PRIMARY KEY (id),
  KEY idx_task (task_id, created_at),
  KEY idx_operator (operator, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='复核操作审计表';

-- 7. 归档表（可选）：TTl 清理冷热分离，结构与 iloc_review_task 相同
-- CREATE TABLE iloc_review_task_archive LIKE iloc_review_task;
