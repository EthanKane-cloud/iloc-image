# Agent 触发方式与端到端验证案例

> v1.0 · 2026-11-30 · 配套：`图片本地化Agent_整合方案_百炼版.md`（唯一编码基线）、`国际商品图片本地化_看板.html`
> 工程根目录：`/Users/ethankane/workspace/iloc-image` ｜ JDK 21 / Spring Boot 3.5.16 / LangChain4j 1.24.1
> **怎么把服务跑起来 / 停掉 / 排障**：`工程启动步骤.md`；本文只讲触发方式与验证案例。
> **`/tasks` 的完整请求/响应数据结构、可执行 case、百炼 API Key 获取与配置**：`接口验证Case与百炼API-Key手册.md`。
> **2026-12-01 口径变更**：复杂背景中文「不处理」（`UNTOUCHED`）、新增非法文字拦截（`BLOCKED` + 打标）、
> 场景从 4 个增加到 5 个；**复核台存储已默认切 MyBatis + MySQL**（`reviewStore=db`），
> 连接/DDL 执行与自检见 `人工复核台设计方案_MyBatis.md` §6；未建表时 `/review/*` 查询返回 503。

---

## 0. 先回答「这个 Agent 该怎么触发」

**结论：它不会自己醒来。** 这是「被动触发 + 状态机推进」型 Agent，不是常驻轮询的自治 Agent。
必须有外部事件把「商品 JSON + 目标语种」递给 `ImageLocalizationOrchestrator.run(...)`，
之后 VISION → GATE → TRANSLATE → RENDER → QC → PUBLISH 才会按固定顺序跑完。

**本次之前工程缺的就是这一层**：12 个核心类编译能过，但没有 `@SpringBootApplication`、
没有配置文件、没有 Controller/MQ/定时任务，也没有任何能递 JSON 进来的入口 —— 所以「代码写完了」并不等于「能跑」。

现在统一收敛到一个门面 `api/LocalizationTrigger.java`：四种触发源只负责把 payload 递过来，
幂等去重、异步化、任务状态、结果留存都在门面里，`Orchestrator` 一行不用改。

| 触发方式 | 适用场景 | 落点 | 本次状态 |
|---|---|---|---|
| **HTTP 异步**（推荐给联调/补触发） | 商品上架后运营手动补跑、外部系统回调 | `POST /api/v1/localization/tasks` → `LocalizationTrigger.submit()` | ✅ 已实现 |
| **MQ 消费者**（生产主力） | 商品主数据变更事件、图片上下架事件，天然带 msgId 做幂等键 | 待补 `@RabbitListener` / `@KafkaListener`，调 `submit(msgId, ...)` | ➕ 需按基础设施补，伪代码见 §2.2 |
| **定时批量**（存量迁移） | 历史商品全量补图、按站点分批生成 | 待补 `@Scheduled` 扫 DB 分页提交 | ➕ 需补，伪代码见 §2.3 |
| **内部直调**（验证/回归/单测） | 本地案例、CI 回归、图片已在内存时的内部调用 | `LocalizationTrigger.runSync()` / `runParsedSync()` | ✅ 已实现 |

> 生产建议：**MQ 为主入口**（削峰 + 重试 + msgId 天然幂等），HTTP 只做补触发与联调，
> 定时任务做存量迁移。三种都走同一个 `submit()`，别各写一套调用链。

---

## 1. 本次补齐的文件

路径相对工程根目录。`✅ 已编译` = 磁盘上真实存在并通过 Maven 真实依赖编译。

| 文件 | 职责 | 状态 |
|---|---|---|
| `src/main/java/com/acme/iloc/IlocApplication.java` | `@SpringBootApplication` 启动类，强制 headless | ✅ |
| `src/main/java/com/acme/iloc/api/LocalizationTrigger.java` | **触发门面**：幂等去重、异步任务池、任务状态、结果查询、强制重算 | ✅ |
| `src/main/java/com/acme/iloc/api/LocalizationController.java` | 4 个 HTTP 端点 + 验证案例端点 | ✅ |
| `src/main/java/com/acme/iloc/config/MockConfig.java` | mock profile 的两个 `ChatModel` bean（名字仍是 `visionModel`/`textModel`） | ✅ |
| `src/main/java/com/acme/iloc/demo/ScriptedChatModel.java` | 脚本化模型：按提示词返回版面/译文/质检/决策 JSON，并统计调用次数 | ✅ |
| `src/main/java/com/acme/iloc/demo/DemoScenario.java` | 4 个验证场景开关 | ✅ |
| `src/main/java/com/acme/iloc/demo/DemoFixtures.java` | Java AWT 现场生成含中文的商品图 + `ParsedPayload` | ✅ |
| `src/main/java/com/acme/iloc/demo/LocalDiskImageStore.java` | mock 专用：成品与原图按案例目录落盘 | ✅ |
| `src/main/resources/application.yml` / `application-mock.yml` / `application-bailian.yml` | 双 profile 配置 | ✅ |
| `demo/run-cases.sh` | 一键跑完 4 个场景 + 打印验收摘要 | ✅ |
| `src/main/java/com/acme/iloc/orchestrator/ImageLocalizationOrchestrator.java` | **改**：新增 `runParsed(...)` 离线入口、`invalidateResults()`、修复并发 warnings、`PUBLISH` 打日志 | ✅ |
| `src/main/java/com/acme/iloc/agent/LocalizationTools.java` | **改**：新增 `invalidateLayoutCache()` | ✅ |
| `src/main/java/com/acme/iloc/config/AgentConfig.java` | **改**：`imageStore()` 限定非 mock profile；显式配置工具错误处理（安全） | ✅ |
| `src/main/java/com/acme/iloc/config/BailianConfig.java` | **改**：限定 `@Profile("bailian")`，默认启动不再要求 API Key | ✅ |

当前共 **20 个源文件 / 53 个 class**，`mvn clean package -DskipTests` 成功产出 30 MB 可执行 jar。

---

## 2. 触发链路与代码落点

### 2.1 时序（HTTP 异步）

```
上游系统 / 运营
  │ POST /api/v1/localization/tasks?dedupKey=SKU-10086-v3&langs=en,ru
  │ body = 原始商品 JSON（不额外包一层）
  ▼
LocalizationController.submit()
  ▼
LocalizationTrigger.submit()           ← 幂等：dedupKey 命中直接返回首次 taskId，不重复计费
  │  tasks[taskId] = QUEUED → RUNNING
  │  triggerPool（独立 4 线程，不复用 ilocPool，避免嵌套 join 饥饿）
  ▼
Orchestrator.run(taskId, productJson, langs, redraw)
  │  INGEST   ProductPayloadParser：https + host 白名单 + 禁重定向 + 10MB/4096px + sha256 去重
  │  VISION   1 次/图，语言无关，结果跨 5 语种共享
  │  GATE     动作① 判定是否含中文；无中文直接 SKIPPED 短路
  │  TRANSLATE→RENDER→QC  语种级 fan-out
  │  PUBLISH  写多语言图片表 / 回调（当前仅打日志）
  ▼
GET /api/v1/localization/tasks/{taskId}  → 完整 PipelineResult
```

**`dedupKey` 怎么给**：生产建议 `productId + 图片版本(或 sha256) + 语种集合 + 提示词版本`。
不传则按「商品 JSON + 语种 + 重绘开关」自动算指纹。MQ 场景直接用 msgId 最省事。

### 2.2 MQ 消费者（需按你的基础设施补）

```java
@RabbitListener(queues = "iloc.image.localization.v1")
public void onProductImageChanged(Message msg) {
    // msgId 天然就是幂等键：重复投递 / 消费重试都不会二次调用模型
    trigger.submit(msg.getMessageProperties().getMessageId(),
                   msg.getBodyAsString(),
                   List.of(Lang.EN, Lang.RU),      // 按投放站点取语种，不要无脑全量 5 语种
                   true,                          // redrawEnabled，模型整体故障时置 false 降级
                   "mq");
    // 结果通过 trigger.query(taskId) 或 PUBLISH 阶段的回调写回商品多语言图片表
}
```

### 2.3 定时批量（存量迁移，需补）

```java
@Scheduled(cron = "0 0 2 * * *")   // 低峰跑，避开模型 RPM/TPM 峰值
public void backfill() {
    productRepo.scanNeedingLocalization(500).forEach(p ->
        trigger.submit("backfill:" + p.id() + ":" + p.imageVersion(),
                       p.toJson(), siteLangs(p.sites()), true, "scheduler"));
}
```

> 两级信号量（图片 8 / 模型 16）在 `Orchestrator` 里，批量任务不需要自己限流，
> 但要保证单批次不要一次灌进几万条把 `triggerPool` 队列撑爆。

---

## 3. 启动与接口

### 3.1 零密钥验证（默认）

```bash
cd /Users/ethankane/workspace/iloc-image
mvn -DskipTests clean package
java -Djava.awt.headless=true -jar target/iloc-image-0.1.0-SNAPSHOT.jar \
     --spring.profiles.active=mock --server.port=18080
# 或 mvn spring-boot:run
curl -s http://127.0.0.1:18080/actuator/health     # {"status":"UP"}
```

`mock` profile 下：**不连百炼、不连外网、不连 OSS**，模型由 `ScriptedChatModel` 顶替，
图片由 `DemoFixtures` 现画，成品落到 `out/case-*/`。

### 3.2 切真百炼

```bash
export ILOC_BAILIAN_API_KEY=sk-xxx
export ILOC_BAILIAN_BASE_URL=https://dashscope.aliyuncs.com/compatible-mode/v1
java -jar target/iloc-image-0.1.0-SNAPSHOT.jar --spring.profiles.active=bailian \
     --iloc.allowed-hosts=your-cdn.example.com
```

`bailian` profile 下 `BailianConfig` 装配 `OpenAiChatModel`（`qwen3-vl-plus` / `qwen-plus`），
`ImageStore` 换成 `InMemoryImageStore` + 本地落盘：成品写 `out/iloc/<imageId>/<sha12>/<lang>_v3.png`、原图写 `out/source/`，响应里的 `RenderedImage.url` 是可直接打开的 `file://` 绝对路径（不再是模拟 CDN 地址）。生产换 OSS/S3 实现或设 `ILOC_PUBLISH_LOCAL_ENABLED=false`。`/demo` 端点仍返回 409（脚本化模型只在 mock 装配）。
北京/新加坡 workspace 的 base-url 与 Key 不通用，配置必须可切换。

### 3.3 接口契约

| 方法 | 路径 | 说明 |
|---|---|---|
| `POST` | `/api/v1/localization/tasks` | 异步提交，body = 原始商品 JSON；query：`langs`、`redraw`、`dedupKey`、`source`；返回 `202 + taskId` |
| `GET` | `/api/v1/localization/tasks/{taskId}` | 查状态与完整 `PipelineResult` |
| `GET` | `/api/v1/localization/tasks` | 任务列表（内存，生产换 DB） |
| `POST` | `/api/v1/localization/tasks/sync` | 同步跑真实商品 JSON（会走 URL 白名单下载） |
| `POST` | `/api/v1/localization/demo` | 零密钥验证案例；query：`case`、`langs`、`redraw` |
| `GET` | `/api/v1/localization/demo/scenarios` | 列出可用场景与验收口径 |

`langs` 默认 `en,ru,ko,ja,zh-TW`；`redraw=false` 是全局降级开关（只出译文 JSON，不出新图）。

---

## 4. 验证案例

### 4.1 案例素材

`DemoFixtures` 生成一张 900×600 白底商品主图：左上两处中文「限时直降」「包邮」，
右侧灰色块模拟商品主体，底部一行纯英文装饰。两处文字与动作① 返回的归一化 bbox 严格对应：

| box | bbox (0–1000) | 原图像素 | 原文 |
|---|---|---|---|
| `b1` | `[60,70,430,150]` | (54,42)–(387,90) | 限时直降 |
| `b2` | `[60,190,430,250]` | (54,114)–(387,150) | 包邮 |

原图留档在 `out/case-ok-*/source/demo_main.png`，成品在同级 `iloc/demo_main/<sha12>/{lang}_v3.png`。

### 4.2 一键跑五个场景

```bash
./demo/run-cases.sh
# 结果 JSON 存到 /tmp/iloc-cases/{ok,skip,qc_fail,complex,illegal}.json
# 单场景：
curl -s -X POST 'http://127.0.0.1:18080/api/v1/localization/demo?case=ok' | jq .
# 非法文字打标：
curl -s -X POST 'http://127.0.0.1:18080/api/v1/localization/demo?case=illegal' \
  | jq '.result.status, .result.complianceHits'
```

> `case` 参数值：`ok` / `skip` / `qc_fail` / `complex` / `illegal`。
> 每个案例独立目录，互不覆盖；切换场景前会自动清两级幂等缓存，不会命中上次结果。
> **2026-12-01 口径**：`complex` = 复杂背景不处理（`UNTOUCHED`）；
> `illegal` = 非法文字拦截（`BLOCKED` + 结构化打标）。

### 4.3 场景结果（`ok/skip/qc_fail` 为 2026-11-30 本机实测；`complex/illegal` 为 2026-12-01 口径 + 单测验证，未实跑）

| 场景 | `result.status` | 图片状态 | 模型调用 视觉/翻译/质检/决策 | 成品图 | 验证点 |
|---|---|---|---|---|---|
| `ok` | `DONE` | 5×`REDRAWN` | **1 / 4 / 5 / 0** | 5 | 主链路全通；视觉只调 1 次跨 5 语种共享；`zh-TW` 走简→繁不调翻译模型（所以是 4 次不是 5 次） |
| `skip` | `DONE` | 1×`SKIPPED` | **1 / 0 / 0 / 0** | 0 | 动作① 判定无中文直接短路，零翻译零重绘，省钱主路径 |
| `qc_fail` | `DONE_WITH_WARNINGS` | 5×`NEEDS_REVIEW` | **1 / 4 / 10 / 10** | 5 | 质检失败 → `@AiService` 决策器首次 `RETRY`、二次 `NEEDS_REVIEW`；成品图已生成但被拦下，不发布 |
| `complex` | `DONE` | 1×`UNTOUCHED` | **1 / 0 / 0 / 0** | 0 | 中文压在商品主体/复杂花纹 → 按 2026-12-01 拍板**不处理**：不擦除、不翻译、不转人工，原图 URL 原样返回 |
| `illegal` | `DONE_WITH_WARNINGS` | 1×`BLOCKED` | **1 / 0 / 0 / 0** | 0 | 命中非法文字清单 → 翻译前整图拦截，`result.complianceHits` 非空，打标交运营判断 |

**肉眼验收**（`ViewImage` 实看）：
- `en`：`Limited Time Deal` / `Free Shipping`，中文擦除干净、无残留笔画、无溢出，右侧商品主体未动。
- `ru`：`Скидка сегодня` / `Бесплатная доставка`，西里尔字母完整，膨胀 1.45 下字号自适应后仍落在框内。
- `zh-TW`：`限時直降` / `免運`，繁体正确、无豆腐块（本机 fallback 到 `SansSerif` 可显示 CJK）。

**异步幂等实测**：同一 `dedupKey=SKU-10086-v1` 连发两次（故意改 body 和语种），
两次都返回同一个 `taskId`，日志打 `dedup hit ... (skip re-run)`；
`GET /tasks/{id}` 返回 `DONE_WITH_WARNINGS`，warning 为
`host not allowed: not-allowed.example.org` —— 顺带验证 SSRF 白名单与「单图失败不拖垮整任务」。

### 4.4 验收清单（照着勾）

- [ ] `GET /actuator/health` 返回 `UP`，日志无 `ToolErrorHandlingNotice` 警告
- [ ] `ok`：`status=DONE`、`images.length=5`、全部 `REDRAWN`、`warnings=[]`
- [ ] `ok`：`modelCalls.visionCalls == 1`、`textCalls == 语种数 - (是否含 zh-TW)`
- [ ] 5 张 PNG 落盘，打开后中文消失、译文完整、商品主体未被改
- [ ] `skip`：`textCalls=0`、`qcCalls=0`、`outputFiles=[]`
- [ ] `qc_fail`：`decisionCalls=2×语种数`，所有图 `NEEDS_REVIEW`，`warnings` 含 `QC failed`
- [ ] `complex`：`DONE`、`textCalls=0`、`outputFiles=[]`、`images[0].status=UNTOUCHED`，`url` 为原图 URL
- [ ] `illegal`：`BLOCKED`、`textCalls=0`、`outputFiles=[]`，`complianceHits` 非空且含 `ruleId`/`matchedTerm`/`suggestion`
- [ ] `GET /review/config` 返回 `rulesVersion=compliance-v1`、`reviewStore=db`、`dbTarget=jdbc:mysql://...`
- [ ] 已执行 `db/review_schema.sql` 且给了 `ILOC_DB_*`：`GET /review/records` / `/review/hits` 能查到上一条留痕与打标；MySQL 里 `iloc_review_task.status=PENDING`、`queue=LEGAL`
- [ ] 本机 DDL 已执行、DB 可用时 `/review/records` 返回 **200**；停库模拟故障时应返回 **503** 且日志有 `review sink failed`，主链路出图结果不受影响
- [ ] 重复 POST 同一 `dedupKey` 返回同一 `taskId`，不产生第二次模型调用
- [ ] `redraw=false` 时返回 `DEGRADED` + 译文 JSON，不出图

---

## 5. 本次验证揪出并修掉的真实问题

| # | 问题 | 影响 | 处理 |
|---|---|---|---|
| 1 | 没有任何启动类 / 配置 / 入口 | 编译通过但完全无法触发，Spring 上下文都起不来 | 补齐 §1 全部文件 |
| 2 | `warnings` 用 `ArrayList`，图片级 + 语种级双层 fan-out 并行写入 | 并发下可能 `ConcurrentModificationException` / 丢 warning | 改 `Collections.synchronizedList`，返回时 `List.copyOf` |
| 3 | 验证案例要走 HTTPS 白名单下载，本地无法造图 | 案例跑不起来 | `Orchestrator.runParsed(...)` 离线入口，与 `run(...)` 共用同一状态机，**不削弱 SSRF 防护** |
| 4 | 幂等缓存 + layout 缓存跨场景命中 | 切换场景后拿到上次的版面/结果，看起来"没生效" | `invalidateResults()` + `invalidateLayoutCache()`，门面统一 `resetForDemo()`；生产对应「版本升级强制重算」能力 |
| 5 | LangChain4j 1.24.1 警告：配置 tools 却未显式设 error handler | 默认把工具异常原文发给模型厂商，可能泄露文件路径/SQL/内部服务信息 | `AgentConfig` 显式配置 `sendExceptionMessageToLlm()` + `failInvocationUnlessVisibleToLlm()`，日志警告消失 |
| 6 | `demo` 参数写成 `case` 但声明的是 `scenario` | 参数被忽略、永远跑默认场景 | 改成 `@RequestParam(value="case", ...)` |
| 7 | 多案例共用同一 objectKey 落盘 | 后跑的案例覆盖前面成品 | `LocalDiskImageStore.beginCase()` 按案例分目录，并留档原图 |
| 8 | `java.awt.*` 与 `java.util.*` 的 `List` 冲突、`ConcurrentMap` 漏 import | 编译失败 | 显式 import；真实 Maven 编译抓出，stub 编译抓不到 |

> 第 5 条是唯一一个「不修也能跑、但上线有安全代价」的问题，值得单独记一笔。

---

## 6. 这个案例验证了什么、没验证什么

**验证了**：触发链路、状态机顺序与分支、幂等、语种级 fan-out、短路、降级、Agent 节点决策、
擦除重绘算法在真实像素上的效果、SSRF 白名单、Spring 装配与 LangChain4j 1.x API 兼容性。

**没验证（必须另做 POC，见整合方案 §11）**：
- 百炼 Qwen-VL 对真实商品图的中文判定召回率、`bbox_2d` 坐标系漂移（`BailianLayoutValidator` 是防线，不是保险）
- `json_object` 非法 JSON 率、代码围栏、字段缺失率
- 模型自判的 `erasureSafe` / `bgType` / `compliance` 与人工标注的一致率（这三个直接决定会不会毁图）
- 复杂背景、压在商品主体上的文字、多语言文字混排
- 真实 RPM/TPM 与两级信号量的匹配、费用模型
- 字体版权与镜像内字体分发（当前 `resolveFont` 找不到 Noto 时 fallback `SansSerif`，生产镜像必须预装 Noto CJK / Cyrillic / KR / JP）

**上线前仍缺的基础设施**：MQ 消费者、主任务/幂等 DB 表（替掉内存 `tasks` / `dedup`）、OSS/S3 版 `ImageStore`、
多语言图片回写与回调、复核台审批写接口与前端承接团队/SLA、
`visloc_*` 指标与告警、非法文字清单范围由法务确认、灰度开关。
**复核台存储已默认切 MyBatis + MySQL**（依赖/装配/XML/状态映射全部落地），
上线前只差执行 `db/review_schema.sql` + 注入 `ILOC_DB_*`，见 `人工复核台设计方案_MyBatis.md` §6。

---

## 7. 常见坑

- **`POST /tasks/sync` 本地跑不通是正常的**：`ProductPayloadParser` 强制 `https` + `iloc.allowed-hosts` 白名单（默认只放行 `cdn.example.com`）+ 禁止重定向，被拦时是 warning 而非异常，任务仍返回 `DONE_WITH_WARNINGS` + `images=[]`。本地验证请用 `/demo`；要测真实 URL，重启时加 `--iloc.allowed-hosts=img.xxx.com`（**启动时注入、改环境变量不重启无效**）。完整排查见 `接口验证Case与百炼API-Key手册.md` §3。
- **别在请求线程里跑全量商品**：`/tasks/sync` 只给联调和单图小流量，生产走 `/tasks` 异步或 MQ。
- **别把 `triggerPool` 和 `ilocPool` 合并**：`Orchestrator` 内部会 `supplyAsync(...).join()`，共用线程池在高并发下有饥饿风险。
- **切换模型/提示词/词表版本后要强制重算**：幂等键已含版本号（`Prompts.VERSION + render-v3 + glossary-v1`），但同一版本的缓存仍需管理接口按 `sha256` 精确失效。
- **`/demo` 是全局单例场景开关**：`ScriptedChatModel` 的 scenario 是进程级 `AtomicReference`，并发跑多个案例会串；验证请串行执行 `run-cases.sh`。生产无此对象。
