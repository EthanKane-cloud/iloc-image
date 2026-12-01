# 国际商品图片中文本地化 Agent · 整合方案（阿里百炼版）

> **编码基线 v1.2 · 2026-11-30 · JDK 21 / Spring Boot 3.5.16 / LangChain4j 1.24.1 / 阿里云百炼**
>
> **权威声明**：本文件是唯一编码基线。`国际商品图片中文本地化Agent_概要设计.md`（架构说明）
> 与 `阿里百炼对接确认与落地方案.md`（查证记录）降为参考；三者如有冲突，以本文件为准。
>
> **工程位置（2026-11-30 迁移）**：`/Users/ethankane/workspace/iloc-image`，项目名 **`iloc-image`**。
> Maven 坐标 `com.acme:iloc-image:0.1.0-SNAPSHOT`，可执行 jar `target/iloc-image-0.1.0-SNAPSHOT.jar`。
>
> **命名状态**：✅ **已拍板（2026-11-30）：不修改，Visloc 建议作废**。项目名 `iloc-image`、
> Java 包名 `com.acme.iloc`、配置前缀 `iloc.*` 全部锁定；幂等键、对象 key、接口字段等数据契约不变。
>
> **启动步骤**：`工程启动步骤.md`（三种启动方式、配置键、启动自检、接口速查、停止、故障排查）
> 配套源码：`src/main/java/com/acme/iloc/` ｜ 构建文件：`pom.xml`（根目录）｜ 可视化：`国际商品图片本地化_看板.html`
> **触发方式与端到端验证案例**：`Agent触发与验证案例.md`（四种触发源、接口契约、四个实测场景、验收清单）

---

## 文档导航

| 章节 | 内容 | 编码时用途 |
|---|---|---|
| §0–§2 | 可行性结论、架构、端到端数据流 | 先读懂链路 |
| **§3** | **编码契约**：数据结构、接口签名、配置键、提示词、幂等键 | **直接抄进代码** |
| **§3.6** | **pom 版本明细 / JDK 21 构建基线** | **建工程第一步** |
| §4 | 模型装配 `BailianConfig.java` | 直接抄进代码 |
| §5–§7 | 状态机、关键算法、异常降级 | 实现编排与兜底 |
| **§8** | **文件 / 类清单（与源码一一对应）** | **对照「哪些已有、哪些要新建」** |
| §9 | 建议编码顺序 | 排任务 |
| §10–§13 | 冲突清单、POC 门槛、验证记录、待拍板 | 上线前核对 |
| **`Agent触发与验证案例.md`** | **怎么触发、怎么启动、怎么跑案例验证** | **代码写完先跑这个** |

---

## 0. 可行性结论（逐环节核对）

**全链路无阻塞项，方案可行。** 两个前置条件：坐标系必须过校验器；上线前跑完 §11 的 POC。

| # | 环节 | 实现 | 外部依赖 | 阻塞项 | 状态 |
|---|---|---|---|---|---|
| 1 | 原数据解析 | Java（Jackson + HttpClient） | 无 | 无 | ✅ 已实现 |
| 2 | 图片尺寸规整 | Java2D，28 对齐 / ≤ maxPixels | 无 | 无 | ✅ 已实现 |
| 3 | 中文判定 + 版面分析 | 百炼兼容模式 `qwen3-vl-plus` | `OpenAiChatModel` + `ImageContent` | bbox 坐标系漂移 | ✅ 已加固（validator） |
| 4 | 结构化输出 | `response_format=json_object` | 百炼 | 无服务端 schema 强约束 | ✅ Java 侧校验兜底 |
| 5 | 五语种翻译 | 百炼 `qwen-plus` 纯文本 | 同上 | 无 | ✅ 已实现 |
| 6 | Agent 节点决策 | `@AiService` + 只读 `@Tool` | LangChain4j | 无 | ✅ 已实现 |
| 7 | 擦除 + 重绘 | Java2D 确定性合成 | 无 | COMPLEX 背景 | ✅ 默认转人工 |
| 8 | 新图回灌质检 | 同 VL 模型 | 百炼 | 无 | ✅ 已实现 |
| 9 | 生成式 inpainting 兜底 | `qwen-image-2.0-pro` | 独立 AIGC 接口 | 正式仅简中/英文 | ⚠️ **默认关闭**，非必需 |
| 10 | 结果回写 / 幂等 / 降级 | Java 状态机 + 缓存 | OSS / DB | 无 | ✅ 接口已定义，实现待接 |

**两项查证结论**：百炼有能干这活的多模态模型（Qwen3-VL / Qwen-OCR，支持 OCR、文本定位、bbox）；LangChain4j 能对接，但**必须走 OpenAI 兼容模式配 `OpenAiChatModel`**，社区 `QwenChatModel` 只承担纯文本。

---

## 1. 整合后的架构

```
商品 JSON
   │ INGEST   ProductPayloadParser：归一化 / SSRF 防护 / sha256 / 去重
   ▼
图片 bytes（原图，永不修改）
   │
   ├─ fitInputSize(w,h,maxPixels) → 28 对齐的「模型输入图」（仅送模型，不用于渲染）
   │
   │ VISION  OpenAiChatModel(qwen3-vl-plus) + ImageContent(base64) + VISION_LAYOUT
   │         response_format=json_object / temperature=0.2 / 非思考模式
   ▼
raw layout JSON ─ stripCodeFence ─ Jackson ─ BailianLayoutValidator.validate(...)
   │             （强制归一到 0–1000，校验越界/倒置/过小框/自洽性）
   ▼
ImageLayout（0–1000 归一化）★ 语言无关，L1 缓存，5 语种共享一次视觉调用
   │
   │ GATE   !containsChinese → SKIPPED（短路）；conf<0.85 / 合规 / 不可擦除 → NEEDS_REVIEW
   ▼
   ├─ TRANSLATE ×N  qwen-plus 纯文本（zh-TW 走简→繁，不调模型）
   ├─ RENDER   ×N  Java2D：外环中位数擦除 + FontMetrics 二分字号 + 按语种断行
   ├─ QC       ×N  新图回灌 VL 模型
   └─ PUBLISH       新对象 key `iloc/{imageId}/{sha}/{lang}_v3.png`，原图不变
```

**三层职责边界**（改动互不扩散）：

| 层 | 职责 | 不负责 |
|---|---|---|
| `MultimodalClient` 适配层 | 传图、剥代码围栏、设置 response_format | 业务语义、坐标校验 |
| `LocalizationTools` 工具层 | 尺寸规整、调用模型、版面校验与缓存 | 编排顺序、重试策略 |
| `ImageLocalizationOrchestrator` 状态机 | 顺序、并行、幂等、重试、降级 | 模型参数、像素操作 |

**为什么 LangChain4j 不直接管视觉调用**：百炼的 `max_pixels`、`detail`、`presence_penalty`、`enable_thinking` 和逐版本坐标适配，框架抽象未必暴露。框架保留在 `AiServices` / `@Tool` / 决策器层；模型调用收敛到 `MultimodalClient` 接口后面。换模型 = 换实现类，Agent 层零改动。

---

## 2. 端到端数据流（每步的输入 / 输出 / 契约）

| 步 | 输入 | 输出 | 契约要点 |
|---|---|---|---|
| 1 | 商品 JSON | `List<ProductImage>` | 兼容 `images[]` / `imageUrls[]`；URL 白名单、禁重定向、≤10MB、≤4096px、image/* |
| 2 | `ProductImage.bytes` | `ModelImage(bytes, png, w, h)` | **仅送模型**。28 对齐、≤ `maxPixels`；统一编码 PNG |
| 3 | `ModelImage` + `VISION_LAYOUT` | raw JSON 字符串 | base64 `ImageContent`；提示词必须含「JSON」；不设 `max_tokens` |
| 4 | raw JSON | `ImageLayout` | `stripCodeFence` → Jackson → `validate(..., AUTO)`；失败抛 `LayoutValidationException` |
| 5 | `ImageLayout` | GATE 决策 | `containsChinese && confidence ≥ 0.85`；boxes 中任一 `compliance / !erasureSafe / COMPLEX` → 人工 |
| 6 | `ImageLayout` + `Lang` | `Translation` | boxId 一一对应；不译词原样出现；zh-TW 走词表 |
| 7 | 原图 bytes + `ImageLayout` + `Translation` | 新图 PNG bytes | **坐标按原图 w/h 还原**；归一化坐标是尺度无关的 |
| 8 | 新图 bytes + `Lang` | `QcResult` | 同样先做尺寸规整；残留中文 / 溢出 / 遮挡 |
| 9 | 全部结果 | `PipelineResult` | 幂等键命中直接返回；单语种失败只标 `DEGRADED` |

> **尺寸契约（最容易写错的一处）**：模型看的是「规整后的图」，渲染用的是「原图」。
> validator 把 bbox 归一到 0–1000（相对模型输入图），`TextBox.toPixels(原图w, 原图h, padding)`
> 再乘原图尺寸还原——只要模型没有再做内部缩放，这个换算就成立。
> `fitInputSize` 的 28 对齐 + `maxPixels` 约束正是为了避免触发模型内部缩放。

---

## 3. 编码契约（可直接抄进代码）

### 3.1 数据结构 `model/Models.java`

| 类型 | 字段 | 备注 |
|---|---|---|
| `enum Lang` | `code, expansion, fontFamily, wordWrap, convertOnly` | `en/ru/ko/ja/zh-TW`；`code` 是 **public 字段**，不是 `code()` |
| `enum BgType` | `SOLID, GRADIENT, TEXTURE, COMPLEX` | TEXTURE/COMPLEX → 不重绘 |
| `ProductImage` | `imageId, url, role, order, bytes, sha256, width, height, mime, ext` | bytes 不进 LLM 上下文 |
| `TextBox` | `id, bbox[4](0–1000), text, bgType, textColorHex, align, fontSizePx, erasureSafe, compliance, ocrConfidence, needsContrastBoost` | `toPixels(w,h,padding)` 还原像素 |
| `ImageLayout` | `imageId, containsChinese, confidence, imageDesc, boxes` | **校验后**才是合法输入 |
| `TranslatedBox` | `boxId, text, lines, fontSizePx, fontFamily` | 模型只给 text，排版由 Java 决定 |
| `Translation` | `lang, glossaryVersion, boxes` | — |
| `QcResult` | `score, residualChinese, overflow, occlusion, issues` | — |
| `RenderedImage` | `imageId, lang, objectKey, url, qc, status` | — |
| `PipelineResult` | `taskId, productId, status, images, warnings, cost` | — |

### 3.2 接口签名

```java
// 模型层：厂商差异全部收敛在这里
public interface MultimodalClient {
    String vision(byte[] image, String mimeType, String prompt);
    String text(String prompt);
    String qc(byte[] renderedImage, String mimeType, String lang, String prompt);
    default byte[] inpaint(byte[] image, List<double[]> bboxes1000, String hint) {
        throw new UnsupportedOperationException("inpaint provider not configured");
    }
}

// 存储层：屏蔽 OSS / S3 / CDN / 本地磁盘
public interface ImageStore {
    void putSource(String imageId, byte[] bytes, String mime);
    byte[] getSource(String imageId);
    String getMime(String imageId);
    String publish(String objectKey, byte[] bytes, String mime);
    byte[] fetch(String objectKey);
    // 成品对外地址：OSS/S3 实现返回真实 CDN URL；本地实现返回 file:// 绝对路径。
    // 默认占位地址只用于尚未接入对象存储的场景，别当真实地址用。
    default String urlFor(String objectKey) { return "https://cdn.example.com/" + objectKey; }
}

// Agent：只输出四态决策，不执行写操作
public interface LocalizationAgent {
    String decide(String stage, String imageId, String lang, String attempt, String toolResult);
    // 返回 {"decision":"PROCEED|RETRY|NEEDS_REVIEW|SKIP","reason":"..."}
}

// 对外入口 A：商品 JSON（URL 列表），由 HTTP / MQ / 定时任务经 LocalizationTrigger 调用
public PipelineResult run(String taskId, String productJson, List<Lang> langs, boolean redrawEnabled);

// 对外入口 B：已解析载荷，绕过 URL 下载与 SSRF 白名单，状态机与 A 完全共用（验证/单测/内部调用）
public PipelineResult runParsed(String taskId, ParsedPayload payload, List<Lang> langs, boolean redrawEnabled);
```

> 所有触发源统一先经过 `api/LocalizationTrigger`：它负责 `dedupKey` 幂等、异步提交、
> 任务状态与结果留存。详见 `Agent触发与验证案例.md` §2。

`@Tool` 四个动作（参数只传 ID / JSON 字符串）：

| 方法 | 签名 | 副作用 |
|---|---|---|
| `analyzeLayout` | `(imageId) → layoutJson` | 只读（带 L1 缓存） |
| `translateLayout` | `(layoutJson, langCode) → translatedJson` | 计费，状态机直调 |
| `redrawImage` | `(imageId, layoutJson, translatedJson, langCode) → objectKey` | 写对象存储，状态机直调 |
| `qcImage` | `(imageId, langCode, objectKey) → qcJson` | 只读 |

> `ReadOnlyTools` 只把 `analyzeLayout` / `qcImage` 挂给 LLM；翻译与重绘有计费和副作用，禁止模型自主触发。

### 3.3 配置键 `application.yml`

| 键 | 示例 | 状态 |
|---|---|---|
| `spring.profiles.active` | `mock`（默认）/ `bailian` | ✅ 已外置（`ILOC_PROFILE`） |
| `server.port` | `18080` | ✅ 已外置（`ILOC_PORT`） |
| `iloc.allowed-hosts` | `cdn.example.com` | ✅ 已实现 |
| `iloc.bailian.api-key` | `${ILOC_BAILIAN_API_KEY}` | ✅ 已实现（仅 bailian profile，缺值启动即失败） |
| `iloc.bailian.base-url` | `https://dashscope.aliyuncs.com/compatible-mode/v1` | ✅ 已实现 |
| `iloc.bailian.vision-model` | `qwen3-vl-plus` | ✅ 已实现 |
| `iloc.bailian.text-model` | `qwen-plus` | ✅ 已实现 |
| `iloc.demo.out-dir` | `out` | ✅ 已实现（仅 mock，成品落盘目录） |
| `iloc.publish.out-dir` | `out` | ✅ 已实现（非 mock 成品/原图落盘根目录，`ILOC_PUBLISH_OUT_DIR`） |
| `iloc.publish.local-enabled` | `true` | ✅ 已实现（`false` 不落盘、URL 回退占位 CDN；生产换 OSS/S3 实现） |
| `iloc.bailian.max-pixels` | `1048576` | 🔧 当前为常量 `DEFAULT_MAX_PIXELS`，建议外置 |
| `iloc.gate.confidence-threshold` | `0.85` | 🔧 当前为常量，建议外置 |
| `iloc.gate.qc-threshold` | `0.80` | 🔧 当前为常量，建议外置 |
| `iloc.render.padding / min-font-ratio / overflow-tolerance` | `3 / 0.50 / 1.08` | 🔧 当前为常量，建议外置 |
| `iloc.oss.*` / `iloc.db.*` / `iloc.mq.*` | — | ➕ 需按实际基础设施补齐 |

> 已落地 3 个配置文件：`application.yml`（公共）、`application-mock.yml`（零密钥验证）、
> `application-bailian.yml`（真实百炼）。`BailianConfig` 只在 bailian profile 加载，
> 因此默认启动不需要 API Key；`mock` profile 下由 `MockConfig` 提供同名 `visionModel` / `textModel` bean。
>
> 地域注意：华北2（北京）/ 新加坡是独立 API Key 与独立地址，`base-url` 必须可切换，跨地域调用鉴权失败。

### 3.4 提示词契约 `agent/Prompts.java`

- `VERSION = "layout-v4/trans-v3/qc-v1"` —— **版本号进幂等键**。任何提示词改动必须升版本，否则新旧结果混用。
  2026-12-01 由 `trans-v2` 升到 `trans-v3`：取消「合规框译文加 `[REVIEW]` 前缀」，因为非法文字改由 Java 侧前置拦截、模型 `compliance` 标记默认不拦，不再需要（也不能）在译文里留标记。
- `VISION_LAYOUT` 硬性条款：只输出 JSON（必须含「JSON」字样，否则 `json_object` 报错）；bbox 用 0–1000 归一化、**禁止输出像素坐标**；繁体中文也算中文；`containsChinese=false` 时 `boxes` 必须为空；压在主体/Logo/人脸/复杂纹理上标 `erasureSafe=false` + `bgType=COMPLEX`；成分/警示/执行标准/认证标 `compliance=true`。
- `translate(layoutJson, lang, brand, glossary)`：boxId 一一对应、不译词原样保留、不加解释性文字；所有框照常翻译，不加 `[REVIEW]` 标记（非法文字/法定标注由 Java 侧前置拦截，本节点收不到被拦的框）。
- `qc(lang, expected)`：目标为 `zh-TW` 时检查「残留简体字」而非「残留中文」。
- **不要设 `max_tokens` 截断**（会产出非法 JSON）；用 `max_completion_tokens` 并留足余量。

### 3.5 幂等键

```
sha256(原图bytes) : lang : layoutPromptVer : visionModelVer : transModelVer : renderVer : glossaryVer
```

两级缓存：L1 `ImageLayout`（`imageId + Prompts.VERSION`，语言无关，5 语种共享）、L2 最终 `RenderedImage`（按幂等键）。生产用 Caffeine/Redis，源码当前为 `ConcurrentHashMap` 示意。

### 3.6 构建与依赖基线（JDK 21 / `pom.xml`）

构建文件在**项目根目录 `pom.xml`**，单模块 Maven 工程，源码路径 `src/main/java/com/acme/iloc/` 即 Maven 默认布局，无需自定义 `<sourceDirectory>`。

```bash
mvn -B -f pom.xml clean compile          # 编译
mvn -B -f pom.xml dependency:tree        # 核对实际解析版本
```

JDK 设置：`<java.version>21</java.version>` + `maven-compiler-plugin` 显式 `<release>21</release>` 与 `-parameters`，避免父 POM 或 IDE 悄悄按 17 编译。本机验证环境 **JDK 21.0.13 (Corretto) / Maven 3.9.16**；`clean package -DskipTests` 结果：**20 个源文件 / 53 个 class，BUILD SUCCESS，0 错误、0 deprecation 警告**，并实际启动跑通四个验证场景。

**版本明细**（查证日期 2026-11-30；「由 BOM 管」= pom 中不写 `<version>`）：

| 坐标 | 版本 | 管理方式 | 用途 | 必需 |
|---|---|---|---|---|
| `org.springframework.boot:spring-boot-starter-parent` | **3.5.16** | `<parent>` 显式 | 依赖 / 插件版本总控 | ✅ |
| `dev.langchain4j:langchain4j-bom` | **1.24.1** | `dependencyManagement` import | 统一 core / open-ai / service 版本 | ✅ |
| `dev.langchain4j:langchain4j` | 1.24.1 | BOM | `AiServices` / `@SystemMessage` / `@UserMessage` / `@V` / `@Tool` / `@P` | ✅ |
| `dev.langchain4j:langchain4j-open-ai` | 1.24.1 | BOM | `OpenAiChatModel` / `ChatModel` / `ImageContent` / `ChatResponse` | ✅ |
| `org.springframework.boot:spring-boot-starter-web` | 3.5.16 | parent | Spring 容器、未来 Controller、Jackson 2 | ✅ |
| `com.fasterxml.jackson.core:jackson-databind` | **2.21.4** | parent BOM | `ObjectMapper` / `JsonNode` | ✅ 显式声明 |
| `com.github.ben-manes.caffeine:caffeine` | 3.2.4 | parent BOM | 生产 L1/L2 缓存（源码暂用 `ConcurrentHashMap`，接入时启用） | 可选 |
| `org.mybatis.spring.boot:mybatis-spring-boot-starter` | **3.0.4** | 显式锁版本（主依赖） | 复核台 DB 持久化：`@MapperScan` / `SqlSessionFactory` / 事务 | ✅ |
| `com.mysql:mysql-connector-j` | 9.7.0 | parent BOM，`scope=runtime` | MySQL 8 驱动 | ✅ |
| `spring-boot-starter-actuator` | 3.5.16 | parent | 健康检查 + 指标出口 | 可选 |
| `spring-boot-configuration-processor` | 3.5.16 | parent，`optional=true` | 配置类元数据 | 可选 |
| `spring-boot-starter-test` | 3.5.16 | parent，`scope=test` | JUnit 5 / Mockito / AssertJ | 测试 |
| `maven-compiler-plugin` | 3.14.1 | parent 插件管理 | `release 21`、`-parameters` | ✅ |
| `spring-boot-maven-plugin` | 3.5.16 | parent 插件管理 | 可执行 jar | ✅ |

**`dependency:tree` 实际解析到的关键传递版本**（写死在明细里方便复现）：

| 组件 | 解析版本 | 组件 | 解析版本 |
|---|---|---|---|
| Spring Framework | 6.2.19 | Jackson (databind/core) | 2.21.4 |
| Tomcat Embed | 10.1.55 | Jackson annotations | 2.21 |
| Logback | 1.5.34 | Micrometer | 1.15.12 |
| JUnit Jupiter | 5.12.2 | Mockito | 5.17.0 |
| `mybatis` | 3.5.17 | `mybatis-spring` | 3.0.4 |
| `HikariCP` | 6.3.3 | `spring-jdbc` | 6.2.19 |
| `mysql-connector-j` | 9.7.0 | `mybatis-spring-boot-starter` | 3.0.4 |
| `langchain4j-core` | 1.24.1 | `langchain4j-reactive-streaming` | **1.24.1-beta34**（传递，beta） |
| `opennlp-tools` | 2.5.12 | `jtokkit` | 1.1.0 |

**LangChain4j 1.x API 迁移清单**（用真实依赖 `javap` 校验过，不是推测；源码已全部同步）：

| 0.3x 旧写法 | 1.24.1 实际 | 影响文件 |
|---|---|---|
| `dev.langchain4j.model.chat.ChatLanguageModel` | `dev.langchain4j.model.chat.ChatModel`（旧类已不存在） | `LangChain4jMultimodalClient` / `AgentConfig` / `BailianConfig` |
| `dev.langchain4j.model.chat.ChatResponse` | `dev.langchain4j.model.chat.response.ChatResponse` | 调用链未显式 import，无需改 |
| `AiServices.builder(...).chatLanguageModel(m)` | `.chatModel(m)` | `AgentConfig` |
| 旧文档称 1.x 必须改写 `responseFormat` | **错**：builder 的 `responseFormat(String)` 在 1.24.1 仍存在，`.responseFormat("json_object")` 可直接用 | `BailianConfig`（§4 已纠正） |
| `JsonNode.fields()` | `properties()`（Jackson 2.21 起标过时） | `ProductPayloadParser` |

**明确不引入的依赖**：`langchain4j-community-dashscope[-spring-boot-starter]`（`QwenChatModel` 多模态无实证，见 §10 冲突 6）、`langchain4j-open-ai-spring-boot-starter`（我们手动装配两个 bean，starter 的自动配置会打架）、OSS / MQ / JDBC SDK（按实际基础设施补，坐标列在 pom 注释里）。

**版本风险（上线前必须处理）**：

1. **Spring Boot 3.5.16 是 3.5.x 的最后一个 OSS 版本**（官方 2026-06-25 发布公告），当前 GA 主线已是 4.2.0；留在 3.5 意味着不再有免费安全补丁。选它是因为源码用 Jackson 2 的 `ObjectMapper`，而 **Boot 4 默认 Jackson 3**（`tools.jackson.*`，包名与默认序列化行为都变了）。上线要么落实商业支持，要么把「升 4.x + Jackson 2/3 迁移」排进计划，不能默认忽略。
2. `langchain4j-open-ai` 传递了 `1.24.1-beta34` 的流式模块，当前链路不用流式；升级 LangChain4j 时留意该 beta 版本变动。
3. 源码依赖 `java.awt` / `javax.imageio`（`java.desktop` 模块）：容器需设 `java.awt.headless=true`，jlink 精简镜像要显式加入 `java.desktop`，字体文件随镜像分发（见 §8）。
4. 升级只需改两处：parent 的 `<version>` 与 `<langchain4j.version>`；但**每次升级都要重跑 `mvn clean compile` + 百炼 POC**，模型坐标系和框架 API 都可能变。

> 版本来源：Maven Central `maven-metadata.xml`（`spring-boot-starter-parent`、`langchain4j-bom`、`langchain4j`，2026-11-30 查询：Boot 最新 4.2.0 / 3.5 线最高 3.5.16；LangChain4j 最新 GA 1.24.1）、Spring 官方发布公告、LangChain4j 官方 API 文档。若本机 `~/.m2` 被沙箱限制写入，构建时加 `-Dmaven.repo.local=<可写目录>`。
>
> **编译通过 ≠ 可以启动**：`pom.xml` 目前只保证 `mvn compile` 通过。`mvn package`（`spring-boot:repackage`）与 `spring-boot:run` 还需要补 `@SpringBootApplication` 主类；启动还需 `src/main/resources/application.yml` 提供 §3.3 的配置键（至少 `iloc.bailian.api-key`、`iloc.bailian.base-url`、`iloc.allowed-hosts`），否则 `@Value` 注入直接失败。

---

## 4. 模型装配 `config/BailianConfig.java`

**依赖**（已在根 `pom.xml` 声明，版本由 §3.6 的 `langchain4j-bom:1.24.1` 管理）：

```xml
<dependency>
  <groupId>dev.langchain4j</groupId>
  <artifactId>langchain4j</artifactId>          <!-- AiServices / 注解 -->
</dependency>
<dependency>
  <groupId>dev.langchain4j</groupId>
  <artifactId>langchain4j-open-ai</artifactId>  <!-- OpenAiChatModel / ChatModel -->
</dependency>
```

不引入 `langchain4j-open-ai-spring-boot-starter`（手动装配 bean 会被自动配置干扰），也不引入 `langchain4j-community-dashscope`（`QwenChatModel` 扛 `ImageContent` 无实证）。

**两个 bean**（名字必须是 `visionModel` / `textModel`，`AgentConfig` 用 `@Qualifier` 注入；返回类型是 1.x 的 `dev.langchain4j.model.chat.ChatModel`）：

```java
@Bean("visionModel")
ChatModel visionModel(apiKey, baseUrl, modelName) {
    return OpenAiChatModel.builder()
        .baseUrl(baseUrl).apiKey(apiKey).modelName("qwen3-vl-plus")
        .temperature(0.2).timeout(Duration.ofSeconds(60))
        .responseFormat("json_object")
        .build();
}
@Bean("textModel")
ChatModel textModel(...) { /* qwen-plus, temperature 0.3 */ }
```

**版本适配点**（只改装配层，不扩散；以真实依赖 `javap` 校验为准，见 §3.6）：

- `builder().responseFormat("json_object")` 在 **LangChain4j 1.24.1 依然可用**，无需改写成 `ChatRequest` / `OpenAiChatRequestParameters`（旧版文档此处说法有误，已纠正）。
- 真正变的是模型接口：`ChatLanguageModel` → `ChatModel`、`ChatResponse` 换包、`AiServices.builder(...).chatLanguageModel(...)` → `.chatModel(...)`。
- 若要按请求覆盖 JSON 模式：`ChatRequest.builder().responseFormat(ResponseFormat.builder().type(JSON).build())`；当前链路全部要求 JSON，bean 级设置即可。
- `json_object` 要求提示词含「JSON」字样；`json_schema` 在图像输入下不可用；不要设 `max_tokens` 截断，也不要开 `enable_thinking`。

> 1.0.0-alpha1 起 `langchain4j-dashscope` 已迁到 community 并改名 `langchain4j-community-dashscope`，该模块**不在本工程依赖中**。

---

## 5. Agent 状态机

| 状态 | 动作 | 百炼参数 | 失败出口 |
|---|---|---|---|
| `INGEST` | 解析 / 下载 / sha256 / 去重 | — | 整包 `FAILED`，单图跳过 |
| `VISION` | 尺寸规整 → `vision()` → 剥壳 → `validate()` | `json_object`, temp 0.2, 非思考 | 退避重试 ×3 → `NEEDS_REVIEW` |
| `GATE` | `containsChinese && conf≥0.85`；合规/不可擦除拦截 | — | `SKIPPED` / `NEEDS_REVIEW` |
| `TRANSLATE` | 每语种一次 `text()`；zh-TW 不调用 | temp 0.3 | 语种级 `DEGRADED` |
| `RENDER` | Java2D 擦除 + 贴字 | — | `NEEDS_REVIEW`（溢出/COMPLEX） |
| `QC` | 新图规整后回灌 `qc()` | `json_object` | 重试 ×1 → `NEEDS_REVIEW` |
| `PUBLISH` | 新 key / 回调 / 审计 | — | 死信队列 |

LLM 只在 `GATE` 低置信、`QC` 不过、工具异常时调 `agent.decide(...)`；模型不可用时保守返回 `NEEDS_REVIEW`，**绝不静默放行**。

---

## 6. 关键算法与调用顺序

### 6.1 `analyzeLayout`（改动最大的一处）

```java
return layoutCache.computeIfAbsent(imageId + ":" + Prompts.VERSION, k -> {
    byte[] original = store.getSource(imageId);
    BufferedImage bi = ImageIO.read(new ByteArrayInputStream(original));
    FitSize fit = BailianLayoutValidator.fitInputSize(bi.getWidth(), bi.getHeight(), DEFAULT_MAX_PIXELS);
    byte[] modelImage = resizeToPng(bi, fit);              // 28 对齐，统一 PNG

    String raw = client.vision(modelImage, "image/png", Prompts.VISION_LAYOUT);
    ImageLayout parsed = read(raw, ImageLayout.class);
    ImageLayout safe = BailianLayoutValidator.validate(
            parsed, fit.width(), fit.height(), BailianLayoutValidator.CoordSystem.AUTO);
    return write(safe);                                     // 缓存校验后的归一化结果
});
```

`validate` 做四件事：按数值自动判定坐标系（出现 >1000 视为像素并按 `modelW/modelH` 归一）、范围检查、几何检查（倒置/过小框）、`containsChinese` 与 boxes 自洽检查。任何一项失败抛 `LayoutValidationException` → 重试 → `NEEDS_REVIEW`。

### 6.2 `render`（`ImageRedrawService`）

`bbox → 原图像素（外扩 3px）` → `erase`（SOLID 外环中位数 / GRADIENT 边缘插值；TEXTURE、COMPLEX 抛异常）→ `fitText`（FontMetrics 二分最大字号，下限 0.50×）→ `wrap`（en/ru 按词，ja/ko/zh-TW 按字符）→ `drawText`（描边、对齐、可选对比度衬底）→ 编码 PNG/JPEG → `store.publish`。溢出抛 `TextOverflowException`，**不硬裁切**。

### 6.3 语种参数

| 语种 | 膨胀 | 字体 | 断行 | 特殊 |
|---|---|---|---|---|
| `en` | 1.15–1.30 | Noto Sans | 词 | 全大写促销语保留 |
| `ru` | **1.30–1.50** | Noto Sans Cyrillic | 词 | 最易溢出，优先缩字号 |
| `ko` | 0.85–1.00 | Noto Sans KR | 字符 | 敬语统一 |
| `ja` | 0.80–0.95 | Noto Sans JP | 字符 | 促销词本地化 |
| `zh-TW` | 1.00 | Noto Sans TC | 字符 | **简→繁 + 词表，不是翻译** |

---

## 7. 异常与降级

| 场景 | 行为 |
|---|---|
| 视觉调用超时 / 429 | 指数退避 + jitter ×3；与两级 `Semaphore` 并发上限对齐百炼 RPM/TPM |
| 返回 ```` ```json ```` 围栏 | `stripCodeFence()` 剥离后再解析 |
| 非法 JSON / 字段缺失 | 计入重试，不直接判死 |
| **bbox >1000 / 越界 / 倒置** | validator 拦截 → 重试 → `NEEDS_REVIEW`，绝不进重绘 |
| `containsChinese=false` | `SKIPPED`，复用原图 |
| 单语种翻译失败 | 该语种 `DEGRADED`，其余照常 |
| `COMPLEX` 背景 / 溢出 | 不重绘，转人工（可选预览） |
| QC 残留中文 | 收紧擦除区域重试 ×1 → 人工 |
| `compliance=true` | 强制人工审 |
| 百炼鉴权失败 / 地域错配 | 快速失败 + 告警，不做无意义重试 |
| 模型整体不可用 | `mode=TRANSLATE_ONLY`，只出译文 JSON |

---

## 8. 文件 / 类清单（与源码一一对应）

> **路径基准**：下表 `xxx/Yyy.java` 均相对于 `src/main/java/com/acme/iloc/`；`pom.xml` 在项目根目录。
> `✅ 可编译` = 磁盘上已有对应文件（共 20 个 `.java` + 3 个 `yml` + 1 个 `pom.xml` + 1 个 `sh`），已用真实 Maven 依赖编译并实际启动跑通；
> `➕ 需补` = 只有职责定义，**尚无实体文件**，需要你自己按基础设施新建。
> 本节只列「文件 ↔ 职责」；每个类里的具体字段与接口签名见 §3。

| 文件 | 职责 | 状态 |
|---|---|---|
| `model/Models.java` | 全部 record / 枚举 / `ImageStore` / 幂等键 | ✅ 可编译 |
| `model/MultimodalClient.java` | 可插拔模型接口 | ✅ 可编译 |
| `parse/ProductPayloadParser.java` | JSON 归一化 / SSRF / sha256 | ✅ 可编译 |
| `adapter/LangChain4jMultimodalClient.java` | `ChatModel` + `ImageContent` + 剥壳（1.24.1 API） | ✅ 可编译 |
| `adapter/BailianLayoutValidator.java` | **尺寸规整 + bbox 归一 + 几何校验** | ✅ 可编译 |
| `agent/Prompts.java` | 版本化提示词 | ✅ 可编译 |
| `agent/LocalizationAgent.java` | `@AiService` 决策器 | ✅ 可编译 |
| `agent/LocalizationTools.java` | `@Tool` ×4 + 只读视图 + 校验接入 | ✅ 可编译 |
| `render/ImageRedrawService.java` | 擦除 + 自适应贴字 | ✅ 可编译 |
| `orchestrator/ImageLocalizationOrchestrator.java` | 状态机 / 并行 / 幂等 / 降级 | ✅ 可编译 |
| `config/AgentConfig.java` | `AiServices.builder(...).chatModel(...).tools(...)` + 内存 ImageStore | ✅ 可编译 |
| `config/BailianConfig.java` | **百炼两个 `ChatModel` bean**（兼容模式） | ✅ 可编译 |
| **`pom.xml`（根目录）** | **JDK 21 / Boot 3.5.16 / LangChain4j 1.24.1 BOM / `mybatis-spring-boot-starter:3.0.4` + `mysql-connector-j`（主依赖）**，见 §3.6 版本明细 | ✅ 真实编译通过 |
| `IlocApplication.java` | `@SpringBootApplication` 主类，强制 headless | ✅ 可编译 |
| `api/LocalizationTrigger.java` | **触发门面**：`dedupKey` 幂等 / 异步任务池 / 任务状态 / 强制重算 | ✅ 可编译 |
| `api/LocalizationController.java` | 异步提交 / 查结果 / 同步 / demo 四类端点 | ✅ 可编译 |
| `config/MockConfig.java` | mock profile 的 `visionModel` / `textModel` bean | ✅ 可编译 |
| `demo/*.java`（4 个） | 脚本化模型、场景开关、fixture 商品图、磁盘版 `ImageStore` | ✅ 可编译 |
| `src/main/resources/application*.yml`（3 个） | §3.3 配置键外置，mock / bailian 双 profile | ✅ 已外置 |
| `工程启动步骤.md`（`docs/` 下） | **三种启动方式 / 配置键 / 启动自检 / 接口速查 / 停止 / 故障排查** | ✅ 已交付 |
| `人工复核台设计方案_MyBatis.md`（`docs/` 下） | 默认 DB + MyBatis 的复核台完整设计与落地说明（`ILOC_DB_*` / DDL / Mapper / API / SLA / 迁移） | ✅ 已交付 |
| `compliance/`（3 个类）+ `resources/compliance-rules.json` | 非法文字拦截模块、版本化规则清单 | ✅ 已实现 |
| `review/`（7 个类）+ `resources/db/review_schema.sql` + `resources/mapper/ReviewMapper.xml` | ReviewSink 钩子、`DbReviewSink`（默认）、`ReviewMyBatisConfig`（@MapperScan）、DO、Mapper 接口与 SQL、DDL | ✅ **默认 DB 存储已落地**；上线前只需执行 DDL + 给 `ILOC_DB_*` |
| `src/main/resources/application.yml` | `spring.datasource.*` 全量 `ILOC_DB_*` 外置、`mybatis.mapper-locations`、`iloc.review.store=db` | ✅ 已配置 |
| `demo/run-cases.sh` | 一键跑完 5 个验证场景并打印验收摘要 | ✅ 脚本已更新（本轮未起服务实跑） |
| MQ 消费者 | `@RabbitListener` / `@KafkaListener` 调 `trigger.submit(msgId, ...)` | ➕ 需按基础设施补 |
| OSS / S3 版 `ImageStore` | 替换内存 / 磁盘占位实现 | ➕ 需按基础设施补 |
| 主任务/幂等表、死信、复核台写接口、结果回调 | 替换内存 `tasks` / `dedup`，承接 `NEEDS_REVIEW`；**复核留痕已走 DB 且本机 DDL 已执行** | ➕ 需补（表已建好） |
| 真实字体文件 | Noto CJK / Cyrillic / KR / JP 随镜像 | ➕ 需补 |

> `mvn -B -f pom.xml clean package -DskipTests` 真实依赖编译通过（JDK 21 / release 21 / **20 个源文件 / 53 个 class / 0 错误**），
> 并产出可执行 jar；`mock` profile 已实际启动跑通四个场景，见 §12 与 `Agent触发与验证案例.md` §4。

---

## 9. 建议编码顺序

1. **基础设施**：根 `pom.xml`（§3.6）、启动类、双 profile 配置、HTTP 触发层已完成并跑通（见 `Agent触发与验证案例.md`）；剩下的是按你的基础设施补 MQ 消费者、真实 `ImageStore`、DB 任务/结果表、`traceId` 埋点，以及按需拆多模块。**先跑 §4 的验证案例再往下写**，能提前暴露装配与状态机问题。
2. **跑通单次视觉调用**：拿 5 张商品图，验证 `ImageContent` 传图、`json_object`、代码围栏、bbox 数值范围。这一步不过不要往下写。
3. **接 validator + GATE**：固定模型输入尺寸，跑 §11 的坐标系 POC，确认 IoU 达标。
4. **接翻译 + 重绘 + QC**：先单语种 `en`，再扩 `ru`（最严）和 `zh-TW`（分支不同），最后全量。
5. **接编排**：并行、幂等、降级、成本与指标，灰度发布。

---

## 10. 整合时已解决的冲突（一致性审查结果）

| # | 冲突 | 解决 | 落点 |
|---|---|---|---|
| 1 | 概要假设 bbox 0–1000，百炼实测可能返回 >1000 像素坐标 | 强制归一 + `AUTO` 判定 + 几何校验 | `BailianLayoutValidator` |
| 2 | validator 需要「模型输入尺寸」，原 `vision()` 签名只有 bytes/mime/prompt | 尺寸规整与校验一起放在工具层，`MultimodalClient` 接口不变 | `LocalizationTools.analyzeLayout` |
| 3 | 模型看规整图、渲染用原图，尺寸不一致 | 归一化坐标尺度无关；用原图 w/h 还原；28 对齐避免内部缩放 | §2 尺寸契约 |
| 4 | `json_schema` 在图像输入下不可用 | 只用 `json_object`；提示词 + Jackson + 重试三保险 | `BailianConfig` / `Prompts` |
| 5 | 提示词改了但幂等键没变会混用新旧结果 | `layout-v3 → layout-v4`，版本号进幂等键 | `Prompts.VERSION` |
| 6 | `QwenChatModel` 不能确定支持 `ImageContent` | 视觉改走 `OpenAiChatModel` 兼容模式；社区模块只做纯文本 | `BailianConfig` |
| 7 | 旧资料称 1.x 必须改写 `response_format` | 真实依赖 `javap` 校验：1.24.1 builder 仍支持 `responseFormat(String)`，保持不变；只收敛到装配层一个方法 | `BailianConfig` / §3.6 |
| 8 | Qwen-OCR 返回代码围栏 | 保留 `stripCodeFence()` | `LangChain4jMultimodalClient` |
| 9 | L1 缓存原本缓存 raw JSON，校验前结果可能非法 | 改为缓存「校验后的归一化 JSON」 | `LocalizationTools` |
| 10 | `json_object` 是 bean 级设置，担心与非 JSON 的 Agent 输出冲突 | `LocalizationAgent` 本来就要求输出决策 JSON，方向一致 | `LocalizationAgent` |
| 11 | Qwen-Image-Edit 是独立 AIGC 接口 + 独立地域 Key | 不复用 `vision()` 通道，保持默认关闭、转人工 | §0 第 9 行 |
| 12 | 命名建议 Visloc 与源码 `iloc` 不一致 | 本版明确沿用 `com.acme.iloc` / `iloc.*`，改名不改数据契约 | 文档头 |
| 13 | 骨架按 0.3x API 写（`ChatLanguageModel`），真实 Maven 编译报 13 个错误 | 全量同步到 1.24.1：`ChatModel` / `.chatModel()` / `ChatResponse` 新包；另修 Jackson 2.21 的 `fields()` 过时调用 | 4 个 Java 文件 / §3.6 |
| 14 | 旧文档按 JDK 17 写、且没有 pom | 用户明确 JDK 21，新增根 `pom.xml` 并显式 `release 21` | `pom.xml` / §3.6 |
| 15 | 12 个核心类编译能过，但没有任何启动类/配置/入口，无法触发 | 补启动类、双 profile 配置、`LocalizationTrigger` 门面与 HTTP 端点；四种触发源统一收敛到门面 | `Agent触发与验证案例.md` §1–§2 |
| 16 | `warnings` 用 `ArrayList`，图片级+语种级双层并行写入 | 改 `Collections.synchronizedList`，返回时 `List.copyOf` | `Orchestrator` |
| 17 | 离线验证必须绕过 HTTPS 白名单下载，但不能削弱 SSRF 防护 | 新增 `runParsed(...)` 入口，与 `run(...)` 共用同一状态机，URL 路径防护不变 | `Orchestrator` / §3.2 |
| 18 | LangChain4j 1.24.1 警告「配置 tools 未显式设 error handler」，默认把工具异常原文发给模型厂商 | `AgentConfig` 显式配置 `sendExceptionMessageToLlm()` + `failInvocationUnlessVisibleToLlm()` | `AgentConfig` |
| 19 | 幂等缓存与 layout 缓存导致验证场景切换后命中旧结果 | `invalidateResults()` / `invalidateLayoutCache()`，同时作为生产「版本升级强制重算」能力 | `Orchestrator` / `LocalizationTools` / `LocalizationTrigger` |

---

## 11. POC 验收标准（上线门槛）

| 项 | 方法 | 门槛 |
|---|---|---|
| 中文判定 | 30–50 张真实商品图（含无中文、艺术字、竖排、小字、水印） | 召回 ≥95%，无中文误判 ≤5% |
| 坐标系 | 原尺寸 / 1024×1024 / 28 对齐各 10 次，人工标注 bbox | IoU ≥0.85；出现 >1000 时 validator 100% 拦截 |
| JSON 稳定性 | 100 次调用 | 非法 JSON ≤2%，字段缺失 ≤2%，围栏 100% 剥离 |
| 模型自判字段 | `erasureSafe` / `bgType` / `compliance` 对人工标注 | 一致率 ≥90% |
| 译文排版 | 五语种各 20 张，重点 `ru` | 无裁切；最小字号 ≥原字号 0.55 |
| 限额对齐 | 压测 | 所选模型 RPM/TPM 与两级 `Semaphore` 无 429 风暴 |

---

## 12. 验证记录

- **真实 Maven 编译**：`mvn -B -f pom.xml clean package -DskipTests`，JDK 21.0.13 / Maven 3.9.16，`javac [debug parameters release 21]`，**20 个源文件 / 53 个 class，BUILD SUCCESS，0 错误、0 deprecation 警告**，产出 30 MB 可执行 jar。依赖来自 Maven Central 实际下载，不是 stub。
- **实际启动与端到端验证（2026-11-30）**：`mock` profile 起 Spring Boot 3.5.16 / Tomcat 10.1.55，`/actuator/health` = UP，日志无 WARN。四个场景实测：`ok` → `DONE` / 5×`REDRAWN` / 模型调用 1-4-5-0 / 5 张 PNG；`skip` → `SKIPPED` / 1-0-0-0 / 0 图；`qc_fail` → 5×`NEEDS_REVIEW` / 1-4-10-10；`complex` → 1×`NEEDS_REVIEW` / 1-0-0-0 / 0 图。英文、俄文、繁中成品已肉眼验收：擦除干净、无溢出、商品主体未改。异步口同 `dedupKey` 两次提交返回同一 `taskId`。完整结果与验收清单见 `Agent触发与验证案例.md` §4。
- `mvn dependency:tree` 已导出并核对实际解析版本（§3.6 第二张表）；`javap` 校验了 `ChatModel` / `ChatResponse` / `AiServices` / `OpenAiChatModelBuilder` / `JsonNode` 的真实签名。
- 历史记录：`javac 21` + 21 个最小依赖 stub 编译（41 个 class、0 错误）只做过语法/类型校验，**已被真实编译取代**；stub 掩盖了 0.3x→1.x 的 API 差异，这也是本版改用真依赖验证的原因。
- HTML 看板：13 个 section（新增 §13 触发与验证）、2 张 SVG、10 张表、无外部资源引用；标签闭合已校验。
- 查证来源见 `阿里百炼对接确认与落地方案.md` §7 与 §3.6 版本来源。模型名称、计费、地域与框架版本会变，上线前以百炼控制台当前模型列表和所用 LangChain4j BOM 的 API 文档为准。

---

## 13. 待拍板（不阻塞编码，阻塞上线）

> **逐条解释、场景说明与建议方案**：`上线决策项说明与建议方案.md`。
> **2026-12-01 拍板**：1/2/3/4/5 已定并已落地或确认不改；第 6 项仍待与商品系统对齐。
> 拍板结论速查见说明文档 §0.1；复核台完整设计见 `人工复核台设计方案_MyBatis.md`。

| # | 决策项 | 状态 | 详见 |
|---|---|---|---|
| 1 | 系统命名是否采纳 Visloc（影响包名/前缀，不影响数据契约） | ✅ **已拍板：不修改**，锁定 `iloc-image` / `com.acme.iloc` / `iloc.*` | 说明文档 §1 |
| 2 | 复杂背景占比 >15% 时是否采购 inpainting 模型 | ✅ **已拍板：不采购；复杂背景中文不处理** → `ImageStatus.UNTOUCHED`，GATE 第 ③ 支 | 说明文档 §2 |
| 3 | 合规文字清单（法务给） | ✅ **已拍板：口径改为非法文字拦截** → `compliance/` 模块 + `compliance-rules.json` + 结构化打标 | 说明文档 §3 |
| 4 | 全量 5 语种 vs 按站点投放语种按需生成 | ✅ **已拍板：全量 5 语种**，翻译中心库全量数据，暂不做地区差异化；代码不改 | 说明文档 §4 |
| 5 | 人工复核台承接方 | ✅ **已拍板：DB 优先 + MyBatis**；**2026-12-01 存储已默认切 DB**（主依赖 / @MapperScan / 状态映射 / 503 隔离全部落地），**本机 DDL 已执行、端到端写入已验证**（云端仍需执行 DDL + `ILOC_DB_*`）；承接团队/SLA/权限仍待定 | `人工复核台设计方案_MyBatis.md` §6 |
| 6 | 线上灰度比例与回滚口径 | 待与商品系统对齐（建议 1%→5%→20%→50%→100% + 双通道回滚） | 说明文档 §6 |

> 「不阻塞编码」是因为骨架已按最保守假设实现：拿不准的一律 `NEEDS_REVIEW`，绝不静默放行；
> 「阻塞上线」是因为 `NEEDS_REVIEW` 无人承接、自动产物无放行规则，图不敢往线上放。
