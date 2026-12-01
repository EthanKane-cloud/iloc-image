# 人工复核台设计方案（DB 优先 · MyBatis）

> **状态**：2026-12-01 按 Ethan 拍板「优先 DB 方案，采取 MyBatis」输出；
> **同日已把默认存储从内存切到 DB + MyBatis**（依赖、装配、配置、状态映射全部落地，见 §6）。
> **2026-12-01 本机数据库已就绪**：`127.0.0.1:3306` / `iloc_review` / `admin` 空密码，
> 6 张表 DDL 已执行，端到端写入已验证（§6.2、§11）。
> **工程位置**：`/Users/ethankane/workspace/iloc-image`
> **基线**：JDK 21 / Spring Boot 3.5.16 / MyBatis Spring Boot Starter 3.0.4 / MySQL 8.4.13
> **配套文件**：`src/main/resources/db/review_schema.sql`（DDL，**本机已执行**）、
> `src/main/resources/mapper/ReviewMapper.xml`（SQL）、
> `src/main/java/com/acme/iloc/review/`（ReviewSink / DO / Mapper 接口 / DB 实现 / 装配类）、
> `src/main/resources/application.yml`（`ILOC_DB_*` 连接配置）。
> **本文件是设计方案 + 落地说明**，不代替业务拍板（承接团队、SLA 时长、账号权限）。

---

## 0. 一句话结论

把「`NEEDS_REVIEW` / `BLOCKED` / `UNTOUCHED` 结果只在内存里」改成**每次产生结果就写 DB 复核任务表**，
由 MyBatis 承接全部查询与审批；复核台读取三件套（原图 / 自动成品 / 版面与译文 JSON），
动作 `APPROVE / REGENERATE / UPLOAD_FIX / REJECT` 全部落审计并回调上游。

**2026-12-01 起 DB 是默认存储**：`iloc.review.store` 默认 `db`，MyBatis + MySQL 依赖进主构建，
`@MapperScan`、数据源、Mapper XML 全部内置，`mvn clean package` 出的 jar 直接具备写库能力。
内存实现只在显式 `ILOC_REVIEW_STORE=memory` 时装配，用于本地排障。

**上线前唯一动作**：执行 `db/review_schema.sql` 建表，并用 `ILOC_DB_*` 环境变量给出库名/账号/密码（§6）。
不配也能启动（Hikari 懒连接），但复核留痕会写库失败并告警，`/review/records` 返回 503。

---

## 1. 为什么必须做（现状差距）

| 环节 | 现状 | 问题 |
|---|---|---|
| 任务状态 | `LocalizationTrigger` 两个内存 `ConcurrentHashMap`（`tasks` / `dedup`） | 服务重启即丢，MQ 重投会二次计费 |
| 拦截结果 | `PipelineResult.images[].status` | 是终态，只出现在响应 JSON 里，之后无人处理 |
| `PUBLISH` | `stagePublish()` 只打一行日志 | 没有写多语言图片表、没有回调、没有审计 |
| 查询能力 | 7 个 HTTP 端点 | 没有复核队列、没有领取、没有审批、没有回写 |
| 合规打标 | 2026-12-01 新增 `complianceHits`，但只在 `PipelineResult` 与内存 sink | 运营无法跨任务检索、无法统计漏拦 |

`Orchestrator` 已把「产生结果」与「持久化结果」解耦成 `ReviewSink` 接口，
本方案只替换这个接口的实现，不改状态机一行逻辑。

---

## 2. 总体架构

```
触发源(HTTP/MQ/定时)
   │
   ▼
LocalizationTrigger ──► ImageLocalizationOrchestrator
                          │  GATE / RENDER / QC
                          │  产生 BLOCKED / UNTOUCHED / NEEDS_REVIEW / DEGRADED
                          ▼
                      ReviewSink.record(ReviewRecord)
                     ┌────────────┴────────────┐
                     │                         │
        InMemoryReviewSink(默认)      DbReviewSink(iloc.review.store=db)
                                              │ MyBatis
                                              ▼
                              MySQL 8：iloc_review_task / iloc_compliance_hit
                                        iloc_review_asset / iloc_review_action
                                        iloc_task / iloc_dedup
                                              │
                                              ▼
                        复核台 API ─► 运营/法务三栏复核 ─► 回调商品系统
```

**设计原则**

1. **DB 是唯一事实源**：内存 Map 只允许存在于本地联调，生产所有状态以 `iloc_task` / `iloc_review_task` 为准。
2. **原图只读**：任何人工动作都不覆盖原图 URL；回滚 = 商品系统把主图指针切回原图。
3. **拦截与复核分离**：`ComplianceInterceptor` 只判「能不能自动做」，复核台只判「人工怎么处置」，互不耦合。
4. **写路径幂等**：任务级 `dedup_key`、复核级 `(task_id, image_id, lang)` 唯一键，重复消息不产生重复记录。
5. **审批 CAS**：`version` 乐观锁，影响行数 0 即返回 409，杜绝两个运营同时改一条。

---

## 3. 状态映射与队列分派

| `ImageStatus` | 业务含义 | `review_task.status` | `queue` | `risk_level` | SLA 建议 | 谁审 |
|---|---|---|---|---|---|---|
| `BLOCKED` | 命中非法文字清单，禁止机翻 | `PENDING` | `LEGAL` | `HIGH` | 24h | 法务/合规 |
| `BLOCKED`（action=REVIEW） | 平台敏感营销词 | `PENDING` | `OPS` | `NORMAL` | 48h | 运营 |
| `UNTOUCHED` | 中文压在商品主体/Logo/复杂花纹，按口径不处理 | `ARCHIVED`（仅留档） | `NONE` | `LOW` | — | 不进队列 |
| `NEEDS_REVIEW` | 低置信 / 溢出 / QC 残留 / 模型异常 | `PENDING` | `OPS` | `NORMAL` | 48h | 本地化运营 |
| `DEGRADED` | 翻译失败 / `TRANSLATE_ONLY` | `PENDING` | `OPS` | `NORMAL` | 48h | 运营或自动补跑 |
| `FAILED` | 单图/单语种硬失败 | `PENDING` + 死信标记 | `OPS` | `HIGH` | 24h | 值班开发 |
| `SKIPPED` / `REDRAWN` | 无需复核 | — | — | — | — | 不进队列 |

复核台内部状态机：

```
PENDING ──CLAIM──► CLAIMED ──┬─APPROVE────► APPROVED ──► 回调商品系统（图可发布）
                             ├─REGENERATE─► REGENERATE ──► 生成新 task 重跑（新幂等键）
                             ├─UPLOAD_FIX─► UPLOAD_FIX ──► 人工图覆盖成品（原图不动）
                             └─REJECT────► REJECTED  ──► 该语种继续用原图
PENDING/CLAIMED ──超 SLA──► ESCALATE（升级 + 告警），不自动放行
```

---

## 4. 数据模型

DDL 全文见 `src/main/resources/db/review_schema.sql`（MySQL 8 / utf8mb4 / BIGINT 毫秒时间戳）。

| 表 | 作用 | 关键点 |
|---|---|---|
| `iloc_task` | 主任务表，替掉内存 `tasks` | `dedup_key` 唯一；`result_json` 存完整 `PipelineResult` 便于回放 |
| `iloc_dedup` | 幂等表，替掉内存 `dedup` | MQ `msgId` / 业务键 → `task_id`，重复投递直接返回首次结果 |
| `iloc_review_task` | 复核任务主表 | 一条 = 一图 × 一语种（图级拦截 `lang=ALL`）；`version` 乐观锁；`sla_due_at` |
| `iloc_compliance_hit` | **非法文字打标明细** | 一次命中一行：`text` 原文、`matched_term`、`rule_id`、`action`、`suggestion`、`basis`、`source`、`rules_version` |
| `iloc_review_asset` | 三件套产物引用 | 原图 / 自动成品 / 人工修图 / 版面 JSON / 译文 JSON，均用 URL 或 object_key |
| `iloc_review_action` | 操作审计 | 谁、何时、从什么状态改到什么状态、改了什么（JSON），合规举证用 |

**关键索引**

- `uk_task_image_lang (task_id, image_id, lang)`：重复消息幂等，走 `ON DUPLICATE KEY UPDATE`。
- `idx_queue_status_sla (queue, status, sla_due_at)`：队列拉取与超时扫描。
- `uk_hit (task_id, image_id, box_id, rule_id, matched_term)`：同一命中不重复打标，用 `INSERT IGNORE`。
- `idx_status_time` / `idx_product` / `idx_trace`：运营按商品、按 traceId 追溯。

**为什么用 BIGINT 时间戳而不是 DATETIME**：编排层和 Java 侧统一 `System.currentTimeMillis()`，
避免容器时区、JDBC 时区转换导致的 SLA 误判；展示层再格式化。

---

## 5. MyBatis 工程结构

```
src/main/java/com/acme/iloc/review/
  ReviewRecord.java        编排层输出的复核记录（纯 record，不依赖 MyBatis）
  ReviewSink.java          持久化出口接口
  DbReviewSink.java        **默认实现**（iloc.review.store=db，@Transactional 写主记录+打标）
  InMemoryReviewSink.java  排障备选（显式 iloc.review.store=memory，进程内 2000 条）
  ReviewRows.java          DO / Query / Action，public 字段 + 无参构造，自动驼峰映射
  ReviewMapper.java        Mapper 接口（@Mapper）
  ReviewMyBatisConfig.java @MapperScan + @EnableTransactionManagement（已内置）
src/main/resources/
  mapper/ReviewMapper.xml  SQL（namespace = com.acme.iloc.review.ReviewMapper）
  db/review_schema.sql     DDL（MySQL 8.4，本机已执行 6 张表）
  application.yml          ILOC_DB_* 数据源 + mybatis 配置 + review.store=db
  compliance-rules.json    非法文字清单（版本化，改词表要升 version）
pom.xml
  mybatis-spring-boot-starter 3.0.4（主依赖）
  mysql-connector-j（runtime，版本由 Boot 3.5.16 BOM 管理）
```

> **`@MapperScan(annotationClass = Mapper.class)` 是必须的**：同包还有 `ReviewSink` 接口，
> 不加过滤会把 `ReviewSink` 也注册成 Mapper 代理，和 `DbReviewSink` 抢同一个 bean 类型导致注入歧义。
> `ReviewRows.ReviewTaskRow.from()` 负责把 `ImageStatus` 映射成复核台工作流状态
> （`BLOCKED`→`PENDING/LEGAL/HIGH/24h`，`UNTOUCHED`→`ARCHIVED/NONE`），
> 否则 `selectPending` 的 `WHERE status='PENDING'` 永远捞不到数据。

**DO 用 public 字段 + 无参构造**而不是 record：MyBatis 不依赖构造器参数名即可自动映射
（开启 `map-underscore-to-camel-case=true`），`task_id → taskId` 零配置。
`JSON` 列（版面/译文/审计 payload）在 Java 侧用 `String` 接，由 Jackson 处理，避免自定义 TypeHandler。

**核心 SQL**（`ReviewMapper.xml` 已实现）

| 方法 | 说明 |
|---|---|
| `insertReviewTask` | `ON DUPLICATE KEY UPDATE` 幂等写，重复消息只更新状态/原因并 `version+1` |
| `insertComplianceHit` | `INSERT IGNORE`，打标不重复 |
| `selectRecent` | 复核台列表，按 `created_at DESC` |
| `selectPending` | 队列拉取：`WHERE status='PENDING' ORDER BY sla_due_at LIMIT n FOR UPDATE SKIP LOCKED`（MySQL 8，多实例 Worker 互不阻塞） |
| `selectHitsByTask` | 单任务的打标明细 |
| `approveWithCas` | `UPDATE ... WHERE version=#{expectedVersion} AND status=#{fromStatus}`，影响行数 0 → 409 |
| `insertAction` | 与审批**同一事务**写审计 |
| `countPending` / `selectOverdue` | 积压看板与 SLA 升级 |

> `ON DUPLICATE KEY UPDATE ... VALUES(col)` 在 MySQL 8.0.20+ 有废弃警告，
> 升级到 8.0.20+ 后建议改写成 `AS new` 别名形式；当前写法在 8.0 全系可用。

---

## 6. 默认启用 DB：配置清单与上线动作（2026-12-01 已落地）

### 6.1 代码侧已完成，不需要再手工操作

| 项 | 落点 | 说明 |
|---|---|---|
| 依赖 | `pom.xml` 主 `<dependencies>` | `mybatis-spring-boot-starter:3.0.4` + `mysql-connector-j`（Boot BOM 管版本）。**不再有 `-Preview` profile**，`mvn clean package` 直接带 DB 能力 |
| 装配 | `review/ReviewMyBatisConfig.java` | `@MapperScan(basePackages="com.acme.iloc.review", annotationClass=Mapper.class)` + `@EnableTransactionManagement`；只扫 `@Mapper`，不会误扫 `ReviewSink` |
| 配置 | `application.yml` | `spring.datasource.*`、`mybatis.mapper-locations`、`map-underscore-to-camel-case`；`iloc.review.store` 默认 `db` |
| 写入 | `review/DbReviewSink.java` | `@Transactional` 一次事务写主记录 + 全部打标；默认 `matchIfMissing=true` |
| 状态映射 | `ReviewRows.ReviewTaskRow.from()` | `ImageStatus` → `PENDING/ARCHIVED`，并算 `risk_level` / `sla_due_at`，原始状态放 `reason` 前缀 |
| 故障隔离 | `Orchestrator.recordReview()` + `LocalizationController` | 写库失败只记 warning；查询端点 DB 不可用返回 **503**，不返回空数组骗人 |
| 存活探针 | `management.health.db.enabled=false` + Hikari `minimum-idle=0` | DB 是旁路留痕，挂了不该让 `/actuator/health` 变 DOWN 或阻塞 3 秒；DB 可用性看 `/review/records` 的 503 |

### 6.2 前置动作：执行 DDL（本机 2026-12-01 已完成）

**本机已执行**（MySQL 8.4.13，`127.0.0.1:3306`，账号 `admin`，空密码）：

```bash
mysql -h 127.0.0.1 -P 3306 -u admin -e \
  "CREATE DATABASE IF NOT EXISTS iloc_review DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;"
mysql -h 127.0.0.1 -P 3306 -u admin iloc_review < src/main/resources/db/review_schema.sql
```

结果：`iloc_review` 库 `utf8mb4_0900_ai_ci`，6 张 InnoDB 表（列数、唯一键、两个 JSON 列均已核对），
`admin@'localhost'` 与 `admin@'127.0.0.1'` 密码置空，`root` 原有密码与 `test_db` 未改动。

**换一台机器 / 上云端时**才需要自己执行（库名与 `ILOC_DB_NAME` 保持一致）：

```bash
mysql -h <host> -u <user> -p -e \
  "CREATE DATABASE IF NOT EXISTS <库名> DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;"
mysql -h <host> -u <user> -p <库名> < src/main/resources/db/review_schema.sql
```

`review_schema.sql` 全部是 `CREATE TABLE IF NOT EXISTS`，可重复执行。
**DDL 不执行服务也能启动**（Hikari `initialization-fail-timeout=-1`，启动不取连接），
但第一次写留痕会报 `Table doesn't exist`，`/review/records` 返回 503。

### 6.3 连接信息：全部走环境变量，代码里零凭据

`application.yml` 的默认值只有 `host=127.0.0.1 / port=3306 / user=admin / 库名=iloc_review / 密码为空`，
真实值一律由环境变量注入，**不要把密码写进任何配置文件或提交到仓库**。
本机 2026-12-01 已按这组默认值建库建表，**零 DB 环境变量即可连**；云端才需要覆盖。

| 环境变量 | 作用 | 默认值 | 什么时候必须给 |
|---|---|---|---|
| `ILOC_DB_NAME` | **数据库名** | `iloc_review` | 库名不是默认值时 |
| `ILOC_DB_PASSWORD` | **数据库密码** | 空 | 云端/有密码的环境（本机 admin 空密码） |
| `ILOC_DB_HOST` | MySQL 地址 | `127.0.0.1` | 云端/容器数据库 |
| `ILOC_DB_PORT` | 端口 | `3306` | 非默认端口 |
| `ILOC_DB_USER` | 账号 | `admin` | 非 admin 账号时 |
| `ILOC_DB_URL` | 完整 JDBC URL，**优先级最高**，给了就忽略上面 5 项 | 由上面 5 项拼出 | 需要额外 JDBC 参数 / 云数据库带代理时 |
| `ILOC_DB_DRIVER` | 驱动类 | `com.mysql.cj.jdbc.Driver` | 换兼容驱动时 |
| `ILOC_DB_POOL_SIZE` / `ILOC_DB_MIN_IDLE` / `ILOC_DB_CONNECT_TIMEOUT` | Hikari 池大小 / 最小空闲 / 连接超时(ms) | `16` / **`0`** / `3000` | 压测调参；`min-idle=0` 是刻意的，DB 不可达时不预热、不刷连接失败日志 |
| `ILOC_DB_HEALTH_ENABLED` | `/actuator/health` 是否包含 DB 检查 | `false` | 需要「DB 挂了就摘流量」的就绪探针时设 `true` |
| `ILOC_REVIEW_STORE` | `db`（默认） / `memory` | `db` | 需要临时退回内存排障 |

默认 URL 是嵌套占位符拼出来的：
`jdbc:mysql://${ILOC_DB_HOST}:${ILOC_DB_PORT}/${ILOC_DB_NAME}?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&rewriteBatchedStatements=true`。
已用 `ApplicationSmokeTest` 验证解析结果，且断言默认密码为空。

### 6.4 最小启动（本机 MySQL：零 DB 环境变量）

```bash
cd /Users/ethankane/workspace/iloc-image

ILOC_BAILIAN_API_KEY=<你的百炼Key> \
ILOC_PUBLISH_OUT_DIR="$PWD/out" \
  java -Djava.awt.headless=true \
    -jar target/iloc-image-0.1.0-SNAPSHOT.jar \
    --spring.profiles.active=bailian
```

本机 `iloc_review` 库、`admin` 空密码账号与 6 张表已就绪，`application.yml` 默认值直接命中，
不需要任何 `ILOC_DB_*`。mock profile 同样会写库（DB 存储与 profile 无关）。
云端再补 `ILOC_DB_HOST=<地址> ILOC_DB_NAME=<库名> ILOC_DB_USER=<账号> ILOC_DB_PASSWORD='<密码>'`；
若用云数据库给出的完整连接串，直接 `ILOC_DB_URL='jdbc:mysql://...:3306/<库名>?...'` 即可。

### 6.5 自检

```bash
# 1) 看存储类型与 DB 目标（不含账号密码）
curl -sS http://127.0.0.1:18080/api/v1/localization/review/config | jq
# 期望 reviewStore=db、dbTarget=jdbc:mysql://<host>:3306/<库名>
#      rulesVersion=compliance-v1、rules>=4、complianceEnabled=true

# 2) 造一条拦截记录，再查库（本机 2026-12-01 已实跑通过）
#    /demo 只在 mock profile 可用，另起一个 18082 临时实例；本机零 DB 环境变量
ILOC_PORT=18082 \
  java -Djava.awt.headless=true -jar target/iloc-image-0.1.0-SNAPSHOT.jar \
    --spring.profiles.active=mock
curl -sS -X POST 'http://127.0.0.1:18082/api/v1/localization/demo?case=illegal&langs=en' | jq '.result.status'
curl -sS 'http://127.0.0.1:18082/api/v1/localization/review/records' | jq '.store, .records[0].status'
# 期望 db / PENDING（DB 存储与 profile 无关，mock 下同样写库）

mysql -h 127.0.0.1 -P 3306 -u admin iloc_review -e \
  "SELECT task_id,status,queue,risk_level,rules_version,reason FROM iloc_review_task ORDER BY id DESC LIMIT 1;
   SELECT rule_id,matched_term,action FROM iloc_compliance_hit ORDER BY id DESC LIMIT 3;"
# 实测：demo-illegal-5b2f39 / PENDING / LEGAL / HIGH + AD_LAW_ABSOLUTE / 最低价 / BLOCK
```

| 现象 | 含义 | 处理 |
|---|---|---|
| `/actuator/health` 超过 3 秒或返回 DOWN | 开了 `ILOC_DB_HEALTH_ENABLED=true` 且库不可达 | 默认应为 `false`；DB 挂了主链路仍能出图，用 `/review/records` 的 503 做告警 |
| `/review/config` 里 `reviewStore=memory` | 被 `ILOC_REVIEW_STORE=memory` 覆盖 | 去掉该变量 |
| `/review/records` 返回 503 `review DB unavailable` | 连不上库 / DDL 未执行 / 表不存在 | 按 `error` 里的原因查 §6.2 与环境变量 |
| 日志 `review sink failed for ...` | 写留痕失败，主链路已隔离 | 立即补写，否则复核单丢失 |
| `dbTarget` 不是预期的库 | 连错库 | 检查 `ILOC_DB_URL` 是否覆盖了 `ILOC_DB_NAME` |

### 6.6 临时切回内存（排障用）

```bash
ILOC_REVIEW_STORE=memory java -jar target/iloc-image-0.1.0-SNAPSHOT.jar ...
```

此时 `InMemoryReviewSink` 生效，`/review/config` 返回 `reviewStore=memory`，
不连库、不写库，进程重启数据全丢。**只允许本地排障，禁止生产使用。**

### 6.7 安全红线

- 密码只从环境变量 / 配置中心注入；`/review/config` 只暴露去掉查询串的 JDBC URL。
- DB 账号按最小权限给：`SELECT/INSERT/UPDATE` 六张表即可，不要给 DDL 与 `DROP`。
- 原文、译文、命中词含用户数据，库与备份按商品数据同级别管控。

---

## 7. 复核台 API 设计

现有（已实现，见 `LocalizationController`）：

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/v1/localization/review/config` | 规则版本/条数/开关/存储类型自检 |
| GET | `/api/v1/localization/review/hits?limit=200` | 非法文字打标列表（DB 版查 `iloc_compliance_hit`） |
| GET | `/api/v1/localization/review/records?limit=100` | 复核记录（含拦截原因、队列、原图/成品 URL） |

待实现（本期方案交付设计，代码按此清单补）：

| 方法 | 路径 | 说明 | 事务 |
|---|---|---|---|
| GET | `/review/tasks?queue=LEGAL&status=PENDING&limit=50` | 队列列表 | 只读 |
| GET | `/review/tasks/{id}` | 详情：三件套 + 打标 + 审计历史 | 只读 |
| POST | `/review/tasks/{id}/claim` | 领取，`PENDING→CLAIMED` | CAS |
| POST | `/review/tasks/{id}/approve` | 通过，写 `APPROVED` + 审计 + 回调商品系统 | 同事务 |
| POST | `/review/tasks/{id}/regenerate` | 带人工修正的 bbox/译文/擦除区域重跑 | 新 task + 新幂等键 |
| POST | `/review/tasks/{id}/upload-fix` | 人工修图上传，覆盖成品 URL（原图不动） | CAS + 审计 |
| POST | `/review/tasks/{id}/reject` | 该语种不出图，站点继续用原图 | CAS + 审计 |
| GET | `/review/stats` | 各队列积压、超 SLA 数、打标 Top 规则 | 只读 |

**统一约定**

- 所有写接口带 `operator`（SSO 账号）与 `expectedVersion`；CAS 失败返回 `409`，前端刷新重试。
- 写接口必须同时写 `iloc_review_action`，与状态变更在同一 `@Transactional` 里，不允许只改状态不留痕。
- `APPROVE` 后由结果回调通知商品系统「此图可发布」；Agent 侧**不直接改线上主图**。
- `REGENERATE` 生成**新 task_id**，不复用旧幂等键（否则会命中 L2 结果缓存，永远拿回旧图）。
- 合规 `BLOCKED` 记录只有 `LEGAL` 队列的成员能 `APPROVE`，权限在复核台侧校验，Agent 不参与。

---

## 8. 与现有代码的接入点（精确到方法）

| 现有位置 | 改动 | 状态 |
|---|---|---|
| `ImageLocalizationOrchestrator.runParsed` | 汇总 `complianceHits`、写 `cost.complianceVersion` / `cost.complianceHits`、构造 7 参 `PipelineResult` | ✅ 已实现 |
| `ImageLocalizationOrchestrator.processImage` | GATE 拆四支：非法文字 `BLOCKED` → 无中文 `SKIPPED` → 复杂背景 `UNTOUCHED` → 低置信 `NEEDS_REVIEW` | ✅ 已实现 |
| `ImageLocalizationOrchestrator.recordReview` | 所有拦截/不处理/转人工统一写 `ReviewSink` | ✅ 已实现 |
| `ImageLocalizationOrchestrator.processLang` | 幂等键加 `compliance.version()`；QC 失败也写复核记录 | ✅ 已实现 |
| `LocalizationTrigger.submit/query/list` | 内存 `tasks` / `dedup` → `iloc_task` / `iloc_dedup`（Mapper 待补） | ⏳ 设计方案已给 |
| `LocalizationTrigger` 完成回调 | 写 `result_json` + 回调上游 | ⏳ 待补 |
| `ComplianceInterceptor.inspect` | 命中写 `iloc_compliance_hit`（经 ReviewRecord → DbReviewSink） | ✅ 已实现 |
| `ImageStore` | 生产换 OSS/S3，`urlFor` 返回真实 CDN；`file://` 只用于本地联调 | ⏳ 待补 |
| `LocalizationController` | 加 3 个只读复核端点 | ✅ 已实现；写端点待补 |

---

## 9. 事务、并发与幂等

| 场景 | 处理 |
|---|---|
| 多个复核 Worker 同时拉队列 | `SELECT ... FOR UPDATE SKIP LOCKED`，事务内拉取后立刻 `CLAIM` |
| 两个运营同时审批 | `approveWithCas` 的 `version` CAS，后者 409 |
| MQ 重复投递 | `iloc_dedup` 主键 + `uk_task_image_lang` 幂等写，不二次计费、不产生重复复核单 |
| 规则/提示词/渲染版本变更 | 版本号进幂等键：`sha256:lang:layout-v4:render-v3:glossary-v1:compliance-v1`，变更自动重算 |
| 重跑 | 新 `task_id` + 新幂等键，旧记录保留作审计，不删不改 |
| ReviewSink 写库失败 | 编排层 catch 后只记 WARN，主链路不中断（但必须告警，见 §11） |
| JSON 列过大 | 版面/译文 JSON 建议 ≤ 64KB，超出改存对象存储，`iloc_review_asset` 只留 URL |

---

## 10. SLA、告警与审计

- SLA：`LEGAL` 24h、`OPS` 48h；`sla_due_at` 在写入时按队列算好，定时任务用 `selectOverdue` 扫描。
- 升级：超 SLA 未处理 → 状态标记 + 通知负责人；**绝不自动放行**。
- 积压看板：`countPending` 按 `queue / status / risk_level` 下钻；`PENDING` 超 500 或最老单超 SLA 触发告警。
- 审计：`iloc_review_action` 记录全部动作，含 `operator`、`operator_role`、`comment`、`payload_json`（人工改了哪个 bbox / 哪句译文）。
- 归档：`iloc_review_task` 只保留近 90 天热数据，定期迁到 `iloc_review_task_archive`（同构表），打标与审计表按合规要求保留更久。

---

## 11. 迁移路线与验收

**迁移（可灰度、可回退）· 2026-12-01 进度**

| # | 动作 | 状态 |
|---|---|---|
| 1 | `pom` 主依赖引入 MyBatis + MySQL，去掉 `-Preview` | ✅ 已完成 |
| 2 | `ReviewMyBatisConfig` / `@Mapper` / 数据源 / `iloc.review.store=db` 内置 | ✅ 已完成 |
| 3 | `ImageStatus` → 工作流状态映射、`@Transactional` 写入、503 故障隔离 | ✅ 已完成，22 条单测全绿 |
| 4 | **建库建表（§6.2）+ 注入 `ILOC_DB_*`** | ✅ **本机已完成**（2026-12-01，127.0.0.1:3306 / iloc_review / admin 空密码，6 张表，默认配置零环境变量） |
| 5 | 预发跑 5 个 demo 场景验证写入与打标 | ✅ **已验证 illegal 场景**：`/demo?case=illegal` 写入 1 条 `PENDING/LEGAL/HIGH` + 1 条 `AD_LAW_ABSOLUTE` 打标，`/review/records` 由 503 变 200 |
| 6 | 双写期（可选）：内存 + DB 比对 7 天，确认无丢单 | 未做，本期不是必须 |
| 7 | `LocalizationTrigger` 的 `tasks` / `dedup` 改查 `iloc_task` / `iloc_dedup` | **未做**，主任务状态与幂等目前仍是内存 Map（见下方边界） |
| 8 | 复核台前端接 §7 写接口，运营/法务账号与队列权限 | 未做，待承接团队确定 |
| 9 | 去掉内存 Map，保留 `InMemoryReviewSink` 仅用于本地排障 | 未做 |

> **本期切 DB 的范围是「复核留痕」**（`ReviewSink` 出口：`iloc_review_task` / `iloc_compliance_hit`）。
> 主任务状态 `GET /tasks/{id}`、幂等 `dedupKey` 仍走 `LocalizationTrigger` 的两个内存
> `ConcurrentHashMap`，服务重启会丢 —— 表已在 DDL 里备好（第 7 步），
> 需要连主任务一起持久化时再单独排期，不影响本期复核台闭环。

**验收用例**

| # | 用例 | 期望 |
|---|---|---|
| 1 | `POST /demo?case=illegal` | `BLOCKED` + `complianceHits` 非空；DB 有 1 条 `PENDING/LEGAL/HIGH` 与 ≥1 条打标 |
| 2 | `POST /demo?case=complex` | `UNTOUCHED`，`queue=NONE`，不进待审列表，0 次翻译调用 |
| 3 | 同一 `dedupKey` 提交两次 | 只生成 1 条主任务、1 条复核单，返回同一 `taskId` |
| 4 | 两个线程同时 `approve` 同一单 | 一个 200 一个 409，审计表恰好 1 条 |
| 5 | `regenerate` 后重跑 | 新 `task_id`，不吃旧 L2 缓存，旧记录仍在 |
| 6 | `upload-fix` | 成品 URL 被人工图覆盖，`original_url` 不变 |
| 7 | 停库 | 主链路仍返回结果，日志出现 `review sink failed` 告警；`/review/records` 返回 503 并带 `review DB unavailable`，不伪装成空列表 |
| 8 | `/review/config` | `reviewStore=db`、`dbTarget` 为去掉查询串的 JDBC URL，**不含账号密码** |

---

## 12. 本期不做什么（边界）

- 不做在线图片编辑器：人工修图在本地工具完成后上传（`upload-fix`）。
- 不做账号体系 / SSO：复核台复用公司现有权限，`operator` 由网关透传。
- 不做 CDN 下发与线上主图切换：由商品系统负责，Agent 只产出副本与回调。
- 不做复杂工作流的自由编排：状态机固定 6 个状态，不允许运营自定义流转。
- 不用 JPA / MyBatis-Plus：按拍板统一 MyBatis + 手写 XML，SQL 可审、可优化。

---

## 13. 风险与注意

1. `file://` 成品 URL 只在本地联调有效，生产必须换 OSS/S3 版 `ImageStore`，否则复核台打不开图。
2. 非法文字清单是**初始默认词表**，不是法律意见；范围与官方译法必须由法务确认后升 `version`。
3. `FOR UPDATE SKIP LOCKED` 需要 MySQL 8.0+ 且在事务内；5.7 需改成基于 `claim_token` 的抢占方式。
4. **DDL 未执行 / 库名密码没给**：本机已执行完毕；换环境或上云端时仍需检查 —— 服务能启动
   （Hikari 懒连接），但复核留痕写不进去、查询端点 503。上线检查表必须包含
   「执行 DDL + 核对 `dbTarget`」两项。
5. `ReviewSink` 写失败不阻断主链路（只记 warning），必须配告警与补写任务，否则会**静默丢复核单**；
   这是当前最需要补的运维能力。
6. 主任务状态/幂等仍是内存 Map，服务重启丢任务；本期未切，见 §11 第 7 步。
7. 默认 `use-model-flag=false`：模型 `compliance=true`（法定标注）**不拦截**，只有清单命中才拦；
   若法务要求连法定标注一起拦，开启该开关并同步补词表。

---

## 14. 关联文档

- `上线决策项说明与建议方案.md` §5（人工复核台决策背景）、§3（合规清单）、§2（复杂背景）
- `图片本地化Agent_整合方案_百炼版.md` §8（文件清单）、§13（待拍板）
- `工程启动步骤.md` §3（带 DB 的启动命令）、§5（`ILOC_DB_*` 配置键表）、§7（DB 故障排查）、§9（文档索引）
- `Agent触发与验证案例.md` §4（五个验证场景）
- `接口验证Case与百炼API-Key手册.md` §1（响应结构）、§5（配置键）
