# iloc-image · 国际商品图片中文本地化 Agent

> 输入商品 JSON（含中文图片 URL），输出 5 语种（en / ru / ko / ja / zh-TW）本地化新图。
> **核心设计口径**：状态机做骨架，LLM 只在边界节点做决策。顺序、并行度、重试、幂等、降级全部硬编码，不交给模型规划——这是生产链路和玩具 Agent 的分界线。

---

## 目录

- [技术栈](#技术栈)
- [快速开始](#快速开始)
- [模块结构](#模块结构)
- [执行流程](#执行流程)
- [API 端点](#api-端点)
- [配置说明](#配置说明)
- [设计取舍](#设计取舍)
- [项目目录](#项目目录)
- [流程图维护](#流程图维护)

---

## 技术栈

| 类别 | 选型 | 版本 | 说明 |
|---|---|---|---|
| 语言 | Java | 21 (Amazon Corretto) | record / switch 箭头 / 文本块 |
| 框架 | Spring Boot | 3.5.16 | Web / Actuator |
| AI 编排 | LangChain4j | 1.24.1 | AiServices / @Tool / @SystemMessage |
| 模型 | 阿里百炼 | qwen3-vl-plus / qwen-plus | OpenAI 兼容模式 |
| JSON | Jackson 2 | Spring Boot BOM 管理 | 切勿升到 Jackson 3（tools.jackson.*） |
| 渲染 | java.awt + javax.imageio | JDK 内置 | headless 模式，离屏 BufferedImage |
| 持久化 | MyBatis + MySQL | 3.0.4 | 复核台持久化 |
| 缓存 | Caffeine（预留） | Spring Boot BOM | 当前 ConcurrentHashMap 示意 |

> **运行时注意**：源码使用 `java.desktop` 模块（java.awt / javax.imageio），容器必须设 `java.awt.headless=true`；jlink 精简镜像需显式加入 `java.desktop` 模块。

---

## 快速开始

### 环境要求

- JDK 21+
- Maven 3.8+
- （可选）MySQL 8.x — 复核台 DB 存储时需要
- （可选）Google Chrome / Chromium — mermaid-cli 导出 SVG 时需要

### 零密钥演示（mock profile，推荐先跑通）

```bash
git clone git@github.com:EthanKane-cloud/iloc-image.git
cd iloc-image

# 启动（默认 mock profile，零 API Key）
mvn spring-boot:run -Dspring-boot.run.profiles=mock

# 另开终端跑验证案例（零外部依赖）
curl -X POST "http://localhost:18080/api/v1/localization/demo?case=ok&langs=en,ru,ko,ja,zh-TW"
```

demo 端点用 `DemoFixtures` 现场生成 900×600 含中文商品图，`ScriptedChatModel` 按提示词返回预设 JSON，**不需要外网、不需要 OSS、不需要百炼 Key**，成品落 `out/case-ok-<shortid>/` 目录。

5 个验证场景：

| case 参数 | 场景 | 预期 |
|---|---|---|
| `ok` | 含中文 → 5 语种 | 5 张新图全部 REDRAWN / DONE |
| `skip` | 无中文 | SKIPPED，零翻译零重绘 |
| `qc_fail` | 质检不合格 | Agent 决策 RETRY → 二次仍失败 → NEEDS_REVIEW |
| `complex` | 中文压商品主体/Logo | UNTOUCHED，按业务口径不处理 |
| `illegal` | 命中非法文字清单 | BLOCKED + 结构化打标 |

### 真实百炼（bailian profile）

```bash
export ILOC_BAILIAN_API_KEY="sk-your-key"
export ILOC_ALLOWED_HOSTS="your-cdn.com"   # SSRF 白名单

mvn spring-boot:run -Dspring-boot.run.profiles=bailian

# 提交真实商品 JSON
curl -X POST "http://localhost:18080/api/v1/localization/tasks?langs=en,ru,ko,ja,zh-TW&redraw=true" \
  -H "Content-Type: application/json" \
  -d '{"productId":"SKU-123","attributes":{"title":"Acme 无线耳机"},"images":[{"url":"https://your-cdn.com/main.png","role":"MAIN"}]}'
```

> **注意**：北京/新加坡 workspace 的 base-url 与 API Key 不通用，`iloc.bailian.base-url` 必须与实际 workspace 匹配。

---

## 模块结构

### 分层架构

```mermaid
flowchart TB
    subgraph API["api · 触发层"]
        CTL[LocalizationController]
        TRG[LocalizationTrigger]
    end
    subgraph ORCH["orchestrator · 编排层"]
        ORC[ImageLocalizationOrchestrator]
    end
    subgraph CORE["核心处理层"]
        PARSE[parse · ProductPayloadParser]
        COMP[compliance · ComplianceInterceptor]
        AGENT[agent · LocalizationAgent/Tools/Prompts]
        RENDER[render · ImageRedrawService]
    end
    subgraph ADAPTER["adapter · 模型适配层"]
        LC4J[LangChain4jMultimodalClient]
        VALID[BailianLayoutValidator]
    end
    subgraph MODEL["model · 领域模型"]
        MODELS[Models · record 数据契约]
        MC[MultimodalClient · 接口]
    end
    subgraph REVIEW["review · 复核台"]
        SINK[ReviewSink]
        DB[DbReviewSink/MyBatis]
    end
    subgraph CONFIG["config · 装配层"]
        AC[AgentConfig]
        BC[BailianConfig]
        MKC[MockConfig]
    end
    subgraph DEMO["demo · 验证案例"]
        DF[DemoFixtures/Scenario]
        SCM[ScriptedChatModel]
        LDISK[LocalDiskImageStore]
    end

    CTL --> TRG --> ORC
    ORC --> PARSE
    ORC --> COMP
    ORC --> AGENT
    ORC --> RENDER
    AGENT --> MC
    MC --> LC4J
    LC4J --> VALID
    ORC --> SINK --> DB
    AC -.装配.-> AGENT
    BC -.提供模型.-> LC4J
    MKC -.提供模型.-> SCM
    DF -.demo.-> TRG
```

### 各模块职责

| 分层 | 模块 | 职责 |
|---|---|---|
| **入口** | `IlocApplication` | SpringBoot 启动，强制 `java.awt.headless=true` |
| **API/触发** | `LocalizationController` | REST 端点：异步提交 / 同步联调 / demo 验证 / 复核台查询 |
| | `LocalizationTrigger` | **所有触发源（HTTP/MQ/定时/CLI）唯一下游门面**：dedupKey 幂等、triggerPool 异步、TaskView 状态机。triggerPool 不复用 ilocPool，防嵌套 supplyAsync+join 饥饿 |
| **编排** | `ImageLocalizationOrchestrator` | **核心状态机**：INGEST→VISION→GATE→TRANSLATE→RENDER→QC→PUBLISH→DONE。硬编码 8 图片级并发 + 16 模型级并发，指数退避重试，幂等缓存 |
| **INGEST** | `ProductPayloadParser` | 纯 Java 零 AI：JSON 归一化 → URL 白名单 + 禁重定向（防 SSRF）→ 下载 → MIME/尺寸/体积校验 → sha256 → 同商品去重 |
| **Agent** | `LocalizationAgent` | LangChain4j `@SystemMessage` 接口，**只做节点决策不做执行**，输出严格 JSON `{decision, reason}` |
| | `LocalizationTools` | 4 个 `@Tool`：analyzeLayout / translateLayout / redrawImage / qcImage。内部类 `ReadOnlyTools` 是只读视图，杜绝模型自主触发计费动作 |
| | `Prompts` | 版本化提示词资产（`VERSION = "layout-v4/trans-v3/qc-v1"`），版本号进幂等键 |
| **适配** | `LangChain4jMultimodalClient` | LangChain4j 1.24.1 实现：Base64 图片 → ImageContent + TextContent → ChatModel.chat()。附带 stripCodeFence 兜底 |
| | `BailianLayoutValidator` | **Qwen-VL 坐标系对抗层**：调用前 28 对齐 + 限 maxPixels，返回后强制归一到 0-1000 + 几何校验，不合格直接拒绝 |
| **模型** | `MultimodalClient` | **可插拔模型接口**（vision/text/qc/inpaint），换模型 = 换实现类，编排层零改动 |
| | `Models` | 全链路 record 数据契约：Lang / BgType / TaskStatus / ImageStatus / ProductImage / TextBox / ImageLayout / Translation / QcResult / RenderedImage / ComplianceHit / PipelineResult / ImageStore |
| **渲染** | `ImageRedrawService` | **全链路唯一确定性环节**：不调生成模型，只改文字框矩形内像素。SOLID 中位数填充 / GRADIENT 线性插值 / TEXTURE\|COMPLEX 抛异常。字号二分搜索自适应 |
| **合规** | `ComplianceInterceptor` | VISION 之后 TRANSLATE 之前，纯 Java 规则精确匹配。命中即整图 BLOCKED：不翻译不重绘不发布，零模型费用 |
| | `ComplianceRule/RuleSet` | 外置 JSON 规则清单，法务改词表不改代码，但**必须同步升 version**（版本号进幂等键） |
| **复核** | `ReviewSink` | 人工复核出口接口 |
| | `DbReviewSink` | **默认实现**：MyBatis 写 MySQL，`@Transactional` 保证主记录 + 打标明细同成功同失败 |
| | `InMemoryReviewSink` | 排障备选，仅 `ILOC_REVIEW_STORE=memory` 时装配 |
| | `ReviewMapper/MyBatisConfig` | `@MapperScan(annotationClass=Mapper.class)` 防止 ReviewSink 接口被误注册 |
| **装配** | `AgentConfig` | 装配 LocalizationAgent（只挂 ReadOnlyTools）+ MultimodalClient + ilocPool + InMemoryImageStore |
| | `BailianConfig` | `@Profile("bailian")` 真实百炼：OpenAiChatModel + responseFormat("json_object") |
| | `MockConfig` | `@Profile("mock")` 用 ScriptedChatModel 顶替两个 ChatModel bean |
| **Demo** | `DemoFixtures` | AWT 现场生成 900×600 含中文商品图，bbox 与 ScriptedChatModel 严格对应 |
| | `DemoScenario` | 5 个验证场景开关：OK / SKIP / QC_FAIL / COMPLEX / ILLEGAL |
| | `ScriptedChatModel` | 按提示词关键字返回预设 JSON，精确统计模型调用次数作为**短路与缓存的验收依据** |
| | `LocalDiskImageStore` | mock profile 专用 ImageStore，每案例独立目录，成品 + 原图落盘 |

---

## 执行流程

### 1. 主链路（触发 → 编排 → 汇总）

```mermaid
flowchart LR
    subgraph Triggers["触发源"]
        T1["HTTP POST /tasks 异步"]
        T2["HTTP POST /tasks/sync"]
        T3["HTTP POST /demo"]
        T4["MQ 消费者 · 预留"]
        T5["定时任务 · 预留"]
    end

    T1 --> CTL[LocalizationController]
    T2 --> CTL
    T3 --> CTL
    T4 -.-> TRG
    T5 -.-> TRG

    CTL --> TRG["LocalizationTrigger<br/>dedupKey 幂等<br/>triggerPool 异步<br/>TaskView 状态机"]

    TRG --> ORC["Orchestrator.run / runParsed"]

    ORC --> ING["INGEST<br/>ProductPayloadParser<br/>URL 白名单 + 下载 + sha256 去重"]
    ING -.->|整包失败| FAILED_EARLY["TaskStatus.FAILED<br/>ingest failed"]

    ING --> SRC["store.putSource 每张图"]
    SRC --> FAN1["图片级 fan-out<br/>Semaphore imageSlots=8"]

    FAN1 --> PIMG["processImage<br/>单图状态机 · 见图2"]
    PIMG --> FAN2["语种级 fan-out<br/>CompletableFuture"]
    FAN2 --> PLANG["processLang<br/>单语种链路 · 见图3"]

    PLANG --> AGG["future.join 汇总<br/>TaskStatus 判定"]
    FAILED_EARLY --> AGG
    AGG --> RESULT["PipelineResult<br/>images / warnings / cost / complianceHits"]
    RESULT --> TRG2["Trigger 更新 TaskView 终态"]
    TRG2 --> RESP["HTTP 202 taskId<br/>GET /tasks/:id 拉结果"]
```

### 2. 单图状态机（VISION + GATE 4 分支）

```mermaid
flowchart TD
    START[processImage 入口] --> V1["VISION<br/>tools.analyzeLayout<br/>retry 3次 + modelSlots=16"]

    V1 --> VC{layoutCache 命中?}
    VC -- 是 --> VJ[layoutJson]
    VC -- 否 --> VP["toModelImage 28对齐 + 限maxPixels<br/>client.vision Prompts.VISION_LAYOUT<br/>BailianLayoutValidator.validate 归一0-1000<br/>写 layoutCache"]
    VP --> VJ
    V1 -.->|异常或JSON非法| VR["NEEDS_REVIEW<br/>recordReview OPS"]

    VJ --> G1["GATE① compliance.inspect<br/>纯 Java 规则匹配<br/>全角半角归一 + 词表 + 正则"]
    G1 --> G1a{命中 hits?}
    G1a -- 是 --> BLK["BLOCKED<br/>原图 URL 原样返回<br/>recordReview LEGAL 或 OPS<br/>不翻译不重绘零模型费用"]
    G1a -- 否 --> G2{GATE② containsChinese?}

    G2 -- false --> SKP[SKIPPED 原图复用]
    G2 -- true --> G3{"GATE③ 任一 box<br/>!erasureSafe 或<br/>bgType=TEXTURE/COMPLEX?"}

    G3 -- 是 --> UNT["UNTOUCHED<br/>业务口径 不处理<br/>recordReview NONE 仅留档"]
    G3 -- 否 --> G4{"GATE④ confidence 低于 0.85?"}

    G4 -- 是 --> AGT["agent.decide GATE<br/>LLM 边界决策"]
    AGT --> AGTr{decision?}
    AGTr -- NEEDS_REVIEW --> NR1["NEEDS_REVIEW<br/>recordReview OPS"]
    AGTr -- Agent异常 --> NR1
    AGTr -- RETRY --> FANOUT
    G4 -- 否 --> FANOUT["语种级 fan-out<br/>对每个 lang 开 processLang"]
```

**GATE 判定优先级**（硬编码，从高到低）：

1. **BLOCKED** — 命中非法文字清单（纯 Java 规则，零模型费用，不翻译不重绘）
2. **SKIPPED** — containsChinese=false，原图复用
3. **UNTOUCHED** — 中文压在商品主体/Logo/复杂花纹上，业务口径「不处理」
4. **NEEDS_REVIEW** — 低置信 + Agent 判定，或 Agent 异常兜底
5. **通过** — 进入语种级 fan-out

### 3. 单语种链路（TRANSLATE → RENDER → QC → PUBLISH）

```mermaid
flowchart TD
    IN[processLang 入口] --> IDEM["幂等键<br/>sha256 : lang : Prompts.VERSION :<br/>RENDER_VERSION : glossary-v1 : compliance.version"]
    IDEM --> IC{results 缓存命中?}
    IC -- 是 --> CACHED[返回缓存 RenderedImage]
    IC -- 否 --> TR["TRANSLATE<br/>tools.translateLayout<br/>retry 3次 + modelSlots=16"]

    TR --> TRC{lang == zh-TW?}
    TRC -- 是 --> TRTW["本地简繁映射 OpenCC4j<br/>不调翻译模型"]
    TRC -- 否 --> TRM["client.text Prompts.translate<br/>解析 Translated JSON<br/>品牌词校验 Acme 必须保留"]
    TRTW --> TROK[Translation JSON]
    TRM --> TROK
    TR -.->|重试3次失败| TRF[DEGRADED translate failed]

    TROK --> RE{redrawEnabled?}
    RE -- false --> RED["DEGRADED TRANSLATE_ONLY<br/>只出译文 JSON 不出新图"]
    RE -- true --> RD["RENDER tools.redrawImage<br/>ImageRedrawService.render"]

    RD --> RD1["boxes 按 y 排序<br/>每框 toPixels PADDING=3"]
    RD1 --> RD2{bgType?}
    RD2 -- SOLID --> RDS[外环 3px 中位数填充]
    RD2 -- GRADIENT --> RDG[上下边缘逐列线性插值]
    RD2 -- TEXTURE 或 COMPLEX --> RDE[UnrenderableBackgroundException]
    RDS --> RD3["fitText 二分搜索字号<br/>范围 0.5x ~ 1.0x<br/>OVERFLOW_TOLERANCE=1.08"]
    RDG --> RD3
    RD3 --> RD3a{最小字号仍放不下?}
    RD3a -- 是 --> RDO[TextOverflowException]
    RD3a -- 否 --> RD4["wrap 断行<br/>en/ru 按词 · ja/ko/zh-TW 按字符"]
    RD4 --> RD5["drawText 贴字<br/>align + 描边 + contrastBoost 衬底"]
    RD5 --> RD6["encode<br/>jpg 先合成白底 · png 直写"]
    RD6 --> RD7["store.publish<br/>objectKey = iloc/imageId/sha12/lang_v3.png"]

    RDE --> NR2["NEEDS_REVIEW<br/>recordReview OPS"]
    RDO --> NR2

    RD7 --> QC1["QC 循环 最多2次<br/>tools.qcImage"]
    QC1 --> QC2["store.fetch 取新图 → toModelImage<br/>client.qc → QcResult"]
    QC2 --> QC3{"score ≥ 0.8 且<br/>!residualChinese 且<br/>!overflow 且 !occlusion?"}
    QC3 -- 是 --> PUB["PUBLISH<br/>log.info<br/>生产写多语言图片表 / 回调 / 审计"]
    QC3 -- 否 --> QCD["agent.decide QC"]
    QCD --> QCDr{decision?}
    QCDr -- RETRY 且首次 --> QC1
    QCDr -- NEEDS_REVIEW 或已重试 --> NR2

    PUB --> CACHEW["results.put idem,result<br/>写幂等缓存"]
    CACHEW --> DONE[RenderedImage status=REDRAWN]
```

### 4. ImageStatus 状态流转

```mermaid
stateDiagram-v2
    [*] --> INGEST

    INGEST --> VISION: parse 成功
    INGEST --> FAILED: parse 失败 整包

    VISION --> GATE: layoutJson 合法
    VISION --> NEEDS_REVIEW: vision failed / JSON 非法

    GATE --> BLOCKED: ① 命中非法文字清单
    GATE --> SKIPPED: ② containsChinese=false
    GATE --> UNTOUCHED: ③ 中文压主体/Logo/复杂花纹
    GATE --> NEEDS_REVIEW: ④ 低置信 + Agent 判定
    GATE --> TRANSLATE: 通过全部四道检查

    TRANSLATE --> DEGRADED: 翻译失败 或 redrawEnabled=false
    TRANSLATE --> RENDER: 翻译成功且需要重绘

    RENDER --> NEEDS_REVIEW: UnrenderableBackground / TextOverflow
    RENDER --> QC: 渲染成功

    QC --> REDRAWN: QC 通过 → PUBLISH
    QC --> QC: 不合格 + Agent RETRY 且首次
    QC --> NEEDS_REVIEW: 不合格 + Agent NEEDS_REVIEW 或已重试

    REDRAWN --> [*]: 成品落 ImageStore
    BLOCKED --> [*]: 原图 URL 返回 + 打标
    SKIPPED --> [*]: 原图复用
    UNTOUCHED --> [*]: 原图 URL 原样返回
    NEEDS_REVIEW --> [*]: 写复核台
    DEGRADED --> [*]: 只返回译文
    FAILED --> [*]
```

**7 个终态**：

| 状态 | 含义 | 产物 |
|---|---|---|
| `REDRAWN` | 重绘新图成功 | 新图 URL（objectKey） |
| `SKIPPED` | 无中文 | 原图 URL 复用 |
| `UNTOUCHED` | 中文压主体/Logo/复杂花纹，业务口径「不处理」 | 原图 URL 原样返回 |
| `BLOCKED` | 命中非法文字清单 | 原图 URL + 结构化打标 |
| `NEEDS_REVIEW` | 模型/质检不确定或渲染失败 | 写入人工复核队列 |
| `DEGRADED` | 只出译文不出新图，或翻译失败 | 译文 JSON |
| `FAILED` | 图片级失败 | 错误信息 |

> `TaskStatus.FAILED`（整包 INGEST 失败）是任务级状态，不产生 RenderedImage。

### 5. 复核台旁路（不阻塞主链路）

```mermaid
flowchart LR
    S1[BLOCKED] --> SINK[recordReview → ReviewSink.record]
    S2[UNTOUCHED] --> SINK
    S3[NEEDS_REVIEW] --> SINK
    S4[DEGRADED] --> SINK
    S5[FAILED] --> SINK

    SINK --> CFG{iloc.review.store}
    CFG -- db 默认 --> DB["DbReviewSink<br/>@Transactional"]
    CFG -- memory 排障 --> MEM["InMemoryReviewSink<br/>2000 条环形队列"]

    DB --> T1[MySQL iloc_review_task]
    DB --> T2[MySQL iloc_compliance_hit]
    T1 -.->|同事务| T2

    DB -.->|失败只 log.warn| SAFE[主链路继续 不被拖垮]

    subgraph Query["查询端点 LocalizationController"]
        Q1[GET /review/hits]
        Q2[GET /review/records]
        Q3[GET /review/config]
    end

    T1 --> Q2
    T2 --> Q1
    Q1 -.->|DB 不可达| E503["503 显式暴露<br/>不返回空数组骗运营"]
    Q2 -.->|DB 不可达| E503

    T1 --> WF["workflowStatus 映射<br/>UNTOUCHED/SKIPPED/REDRAWN → ARCHIVED<br/>其余 → PENDING<br/>slaDueAt LEGAL=24h · OPS=48h"]
```

> **流程图源文件**（`.mmd`）与 **SVG 导出**均在 [`docs/`](docs/) 目录，可用 `mmdc` 重新渲染维护。

---

## API 端点

| 方法 | 路径 | 说明 |
|---|---|---|
| `POST` | `/api/v1/localization/tasks` | 异步提交（返回 202 + taskId），dedupKey 幂等 |
| `GET` | `/api/v1/localization/tasks/{taskId}` | 查任务状态与结果 |
| `GET` | `/api/v1/localization/tasks` | 列出所有任务 |
| `POST` | `/api/v1/localization/tasks/sync` | 同步跑真实商品 JSON（联调用） |
| `POST` | `/api/v1/localization/demo` | 零密钥验证案例（仅 mock profile） |
| `GET` | `/api/v1/localization/demo/scenarios` | 列出可用验证场景 |
| `GET` | `/api/v1/localization/review/hits` | 运营查非法文字打标 |
| `GET` | `/api/v1/localization/review/records` | 查复核记录（BLOCKED/UNTOUCHED/NEEDS_REVIEW） |
| `GET` | `/api/v1/localization/review/config` | 启动自检：规则版本/条数/开关/存储类型 |

---

## 配置说明

### 核心配置项（application.yml）

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `spring.profiles.active` | `bailian` | `mock`（零密钥）或 `bailian`（真实模型） |
| `server.port` | `18080` | 服务端口 |
| `iloc.allowed-hosts` | `img.shetu66.com` | SSRF 白名单，逗号分隔，精确 host 匹配 |
| `iloc.compliance.enabled` | `true` | 是否启用非法文字拦截 |
| `iloc.compliance.rules-location` | `classpath:compliance-rules.json` | 规则文件位置 |
| `iloc.review.store` | `db` | 复核台存储：`db`（MySQL）/ `memory`（进程内） |
| `iloc.publish.out-dir` | `out` | 成品本地落盘目录 |
| `iloc.bailian.api-key` | env `ILOC_BAILIAN_API_KEY` | 百炼 API Key |
| `iloc.bailian.base-url` | env `ILOC_BAILIAN_BASE_URL` | 百炼 OpenAI 兼容端点 |
| `iloc.bailian.vision-model` | `qwen3-vl-plus` | 视觉模型 |
| `iloc.bailian.text-model` | `qwen-plus` | 文本模型 |

### 环境变量

| 变量 | 用途 |
|---|---|
| `ILOC_PROFILE` | 切换 profile（mock/bailian） |
| `ILOC_BAILIAN_API_KEY` | 百炼 API Key |
| `ILOC_BAILIAN_BASE_URL` | 百炼端点（不同 workspace 不通用） |
| `ILOC_ALLOWED_HOSTS` | SSRF 白名单 |
| `ILOC_DB_HOST` / `PORT` / `NAME` / `USER` / `PASSWORD` | MySQL 连接信息 |
| `ILOC_REVIEW_STORE` | 复核台存储类型（db/memory） |
| `ILOC_COMPLIANCE_RULES` | 合规规则文件外部路径 |

---

## 设计取舍

| # | 决策 | 理由 |
|---|---|---|
| 1 | **状态机硬编码顺序，LLM 只做边界决策** | 生产链路和玩具 Agent 的分界线：顺序/并行度/重试/幂等/降级不能交给模型 |
| 2 | **模型抽象收敛到 MultimodalClient 接口** | 不让 LangChain4j 直接绑厂商 API，换模型 = 换实现类，编排层零改动 |
| 3 | **图片二进制绝不进 LLM 上下文** | `@Tool` 参数只有 imageId/JSON，bytes 走 ImageStore 侧信道，避免 token 与序列化双重灾难 |
| 4 | **两级幂等缓存** | layoutCache（imageId+提示词版本，5 语种共享）+ results（sha256+lang+全部版本号） |
| 5 | **版本号进幂等键** | Prompts.VERSION / RENDER_VERSION / glossary-v1 / compliance.version 任一变更 → 自动重算，不会新旧结果混用 |
| 6 | **合规拦截前置且纯 Java** | VISION 之后 TRANSLATE 之前，规则匹配零成本零幻觉，命中即 BLOCKED，不给模型翻译非法文案的机会 |
| 7 | **坐标对抗层 BailianLayoutValidator** | 实测与官方文档冲突（Qwen3-VL 声明 0-1000 但实测返回像素值），调用前 28 对齐规避内部缩放，返回后强制归一 + 校验 |
| 8 | **确定性渲染 ImageRedrawService** | 全链路唯一可单测可复现可回滚的环节，模型只给译文文本，Java 侧是排版最终权威 |
| 9 | **触发门面解耦 LocalizationTrigger** | HTTP/MQ/定时/CLI 唯一下游，生产把内存 tasks/dedup 换成 Redis+DB 即可，Orchestrator 一行不改 |
| 10 | **保守失败** | decide() catch 任何异常一律返回 NEEDS_REVIEW；recordReview 失败只 log.warn；DB 不可达时查询端点显式 503 不返回空数组 |

---

## 项目目录

```
iloc-image/
├── src/main/java/com/acme/iloc/
│   ├── IlocApplication.java              # 启动入口（强制 headless）
│   ├── api/                              # 触发层
│   │   ├── LocalizationController.java   # REST 端点
│   │   └── LocalizationTrigger.java      # 触发门面（幂等/异步）
│   ├── orchestrator/                     # 编排层
│   │   └── ImageLocalizationOrchestrator.java  # 核心状态机
│   ├── parse/                            # INGEST 层
│   │   └── ProductPayloadParser.java     # JSON 解析 + SSRF 防护 + 下载
│   ├── agent/                            # Agent 层
│   │   ├── LocalizationAgent.java        # LLM 节点决策器
│   │   ├── LocalizationTools.java        # 4 个 @Tool 动作
│   │   └── Prompts.java                  # 版本化提示词
│   ├── adapter/                          # 模型适配层
│   │   ├── LangChain4jMultimodalClient.java  # LangChain4j 实现
│   │   └── BailianLayoutValidator.java   # Qwen-VL 坐标校验
│   ├── model/                            # 领域模型
│   │   ├── Models.java                   # 全链路 record 契约
│   │   └── MultimodalClient.java         # 可插拔模型接口
│   ├── render/                           # 渲染层
│   │   └── ImageRedrawService.java       # 确定性擦除 + 重绘
│   ├── compliance/                       # 合规拦截层
│   │   ├── ComplianceInterceptor.java    # 纯 Java 规则匹配
│   │   ├── ComplianceRule.java           # 规则定义
│   │   └── ComplianceRuleSet.java        # 规则清单
│   ├── review/                           # 复核台层
│   │   ├── ReviewSink.java               # 出口接口
│   │   ├── DbReviewSink.java             # MySQL 实现（默认）
│   │   ├── InMemoryReviewSink.java       # 进程内实现（排障）
│   │   ├── ReviewRecord.java             # 领域记录
│   │   ├── ReviewRows.java               # MyBatis 行对象
│   │   ├── ReviewMapper.java             # MyBatis Mapper
│   │   └── ReviewMyBatisConfig.java      # @MapperScan 装配
│   ├── config/                           # 装配层
│   │   ├── AgentConfig.java              # Agent + MultimodalClient + ilocPool
│   │   ├── BailianConfig.java            # 真实百炼模型
│   │   └── MockConfig.java               # 脚本化模型
│   └── demo/                             # 验证案例
│       ├── DemoFixtures.java             # AWT 现场生成图
│       ├── DemoScenario.java             # 5 场景开关
│       ├── ScriptedChatModel.java        # 脚本化"模型"
│       └── LocalDiskImageStore.java      # 本地落盘
├── src/main/resources/
│   ├── application.yml                   # 主配置
│   ├── application-mock.yml              # mock profile
│   ├── application-bailian.yml           # bailian profile
│   ├── compliance-rules.json             # 非法文字规则清单
│   ├── db/review_schema.sql              # 复核台 DDL
│   └── mapper/ReviewMapper.xml           # MyBatis SQL
├── src/test/java/                        # 测试
├── docs/                                 # 设计文档 + 流程图源文件
│   ├── flow-01-main-pipeline.mmd/svg     # 主链路
│   ├── flow-02-image-state-machine.mmd/svg  # 单图状态机
│   ├── flow-03-language-pipeline.mmd/svg    # 单语种链路
│   ├── flow-04-image-status-transition.mmd/svg  # 状态流转
│   ├── flow-05-review-sink.mmd/svg       # 复核台旁路
│   └── *.md / *.html                     # 设计文档
├── demo/run-cases.sh                     # 验证案例脚本
├── out/                                  # 本地成品输出目录
└── pom.xml                               # Maven 构建
```

---

## 流程图维护

流程图源文件（`.mmd`）与 SVG 导出均在 [`docs/`](docs/) 目录。修改 `.mmd` 后重新渲染：

```bash
cd docs
PUPPETEER_EXECUTABLE_PATH="/Applications/Google Chrome.app/Contents/MacOS/Google Chrome" \
  bash -c 'for f in flow-*.mmd; do npx --yes @mermaid-js/mermaid-cli -i "$f" -o "${f%.mmd}.svg"; done'
```

> **注意**：mermaid-cli 对多行 `%%` 注释有兼容性问题（会把连续注释合并成 `%%%%` 导致解析失败），注释头保持单行。虚线带文字统一用 `-.->|text|` 语法，不用旧版 `-. text .->`。

---

## 相关文档

- [国际商品图片中文本地化Agent_概要设计](docs/国际商品图片中文本地化Agent_概要设计.md)
- [图片本地化Agent_整合方案_百炼版](docs/图片本地化Agent_整合方案_百炼版.md)
- [阿里百炼对接确认与落地方案](docs/阿里百炼对接确认与落地方案.md)
- [人工复核台设计方案_MyBatis](docs/人工复核台设计方案_MyBatis.md)
- [接口验证Case与百炼API-Key手册](docs/接口验证Case与百炼API-Key手册.md)
- [Agent触发与验证案例](docs/Agent触发与验证案例.md)
- [上线决策项说明与建议方案](docs/上线决策项说明与建议方案.md)
- [工程启动步骤](docs/工程启动步骤.md)
