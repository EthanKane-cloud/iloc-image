# 国际商品图片中文本地化 Agent — 概要设计

> v0.1 · 2026-11-30 · JDK 21 / Spring Boot 3.5.16 / LangChain4j 1.24.1（版本以整合方案 §3.6 与根 `pom.xml` 为准）
> 输入：商品 JSON + 图片 URL 列表｜输出：擦除中文并贴回译文的**新图片**（en / ru / ko / ja / zh-TW）
>
> ⚠️ **状态：架构参考。编码以《图片本地化Agent_整合方案_百炼版.md》为唯一基线**；
> 本文件中的模型装配、提示词版本与坐标系假设已在整合版中修订。

---

## 0. 结论先行

**做成「状态机做骨架 + LLM 在节点内做决策」的半自主 Agent，链路三段解耦：一次多模态版面分析（语言无关、可缓存）→ N 次纯文本翻译 → N 次确定性图像重绘。不要用一次端到端多模态生成直接吐新图。**

三条理由：

1. **成本**：视觉分析 1 次/图、翻译 N 次但走便宜的纯文本模型、重绘 0 模型调用。若用一个图像生成模型端到端重画，5 语种就是 5 次最贵的调用，且结果不可复现。
2. **可审**：译文是结构化 JSON，能在出图前人工改、能过法务、能回滚。端到端生成把译文埋进像素里，错了只能重画。
3. **可控**：擦除 + 贴字是确定性算法，字号/换行/溢出可单测；生成式 inpainting 会改坏商品主体（logo、模特、合规标签），电商图不可接受。

**两个业务动作映射到链路**：

| 业务动作 | Agent 节点 | 说明 |
|---|---|---|
| ① 识别图片是否含中文 | `VISION` + `GATE` | 多模态模型输出 `containsChinese` + 置信度 + 中文区域坐标。不含中文 → **短路，零翻译零重绘**，这是全链路最大的省钱点 |
| ② 含中文图片识别后翻译并生成新图 | `TRANSLATE` + `RENDER` + `QC` | OCR 原文、按目标语种翻译、擦除原字、贴回译文、回灌质检 |

动作 ① 的视觉分析同时产出动作 ② 需要的 bbox 与原文，**一次调用喂两个动作**，Agent 对外仍暴露两个独立 Tool 以保留语义和独立重试能力。

---

## 1. 范围与边界

- **入口**：商品 JSON（消息 / OpenAPI），含 `imageUrls`，图片在对象存储或 CDN。
- **出口**：每图 × 每目标语种一张新图，新对象 key；产出结果清单 JSON + 质检报告；**原图永不覆盖、永不删除**。
- **语种**：`en` 英文、`ru` 俄文、`ko` 韩文、`ja` 日文、`zh-TW` 繁体中文。
- **不做**：商品标题/详情文本的本地化、视频、PDF、动态图首帧（可后续扩展 `ProductAsset` 抽象）。
- **质量红线**：合规类文字（成分、警示、生产日期、认证标识）不得自动发布，强制 `NEEDS_REVIEW`。

---

## 2. 五个关键决策

| # | 决策 | 取舍 |
|---|---|---|
| D1 | 视觉理解与翻译**解耦** | 视觉结果 `ImageLayout` 语言无关，5 语种共享一次调用；翻译改 N 次不用重跑视觉。代价是多一层中间结构要维护 |
| D2 | 重绘**主路径 = Java 确定性合成**，生成式 inpainting 仅兜底 | 可控、可测、可回滚、成本近零。代价：纯色/渐变/规则纹理之外的复杂背景需人工或模型兜底 |
| D3 | **半自主 Agent**，不做无限 ReAct | 生产系统要可预测的重试/幂等/限流，LLM 只在节点内决定「这段文字怎么译、这个框能不能擦」。外层状态机硬编码，不交给模型规划 |
| D4 | `zh-TW` **不是翻译** | 简体中文 → 繁体中文是字符集转换 + 用语本地化（「包邮」→「免運」）。单列分支走 OpenCC/词表，质检项也改为「是否残留简体字」而非「是否残留中文」 |
| D5 | 原图只读，新图新 key | `iloc/{productId}/{imageHash}/{lang}_{pipelineVer}.{ext}`，天然支持灰度、A/B、回滚 |

---

## 3. 原数据解析层（纯 Java，零 AI）

### 3.1 输入样例

```json
{
  "productId": "SKU-88231",
  "site": "global",
  "title": "无线降噪耳机",
  "images": [
    {"imageId": "im_01", "url": "https://cdn.example.com/p/88231/main.webp", "role": "MAIN"},
    {"imageId": "im_02", "url": "https://cdn.example.com/p/88231/detail_1.jpg", "role": "DETAIL"},
    {"imageId": "im_03", "url": "https://cdn.example.com/p/88231/sku_a.png",  "role": "SKU", "skuCode": "BLACK"}
  ],
  "attributes": {"brand": "Acme", "category": "耳机"}
}
```

### 3.2 解析职责

1. **归一化**：任意层级（兼容 `imageUrls` 字符串数组 / `images[]` 对象数组 / 富文本里的 `<img>`）统一成 `ProductImage(imageId, url, role, order, bytes, sha256, w, h)`。混合来源时加 `PayloadAdapter` 策略层。
2. **URL 安全**：域名白名单 + 私有桶签名转换；禁 `file:` / 内网 IP / 重定向到内网（SSRF）；单图 ≤ 10 MB、边长 ≤ 4096 px；`Content-Type` 必须 `image/*`；`HttpClient` 连接/读取双超时。
3. **去重**：按 `sha256(bytes)` 去重，同商品多图重复、跨商品同图都能命中全局缓存。
4. **元数据留存**：`role` 决定策略（MAIN 图质检最严、SKU 图禁止改动商品主体、DETAIL 图可放宽字号），`attributes.brand` 进术语表白名单。
5. **失败隔离**：单图下载/解码失败记 warning 继续，不阻断整商品；整 JSON 解析失败才判 `FAILED`。

---

## 4. Agent 场景设计（LangChain4j）

### 4.1 角色分工

```
Supervisor（Java 状态机，不调模型，硬编码）
   ├── LocalizationAgent  @AiService  —— 节点内决策：版面判定解释、译文润色、失败归因
   └── LocalizationTools  @Tool ×4   —— 真正干活的副作用工具
```

`@AiService` 只负责「拿到 Tool 结果后判断下一步是否需要人工/是否需要换策略」，**不负责编排顺序**。编排顺序、并行度、重试、幂等全在 `ImageLocalizationOrchestrator`。这是 D3 的落地方式。

### 4.2 状态机

| 状态 | 输入 | 动作 | 成功出口 | 失败出口 |
|---|---|---|---|---|
| `INGEST` | 商品 JSON | 解析 / 下载 / hash / 去重 | `VISION` | `FAILED`（JSON 坏）/ 单图跳过 |
| `VISION` | 图片 bytes | 多模态结构化输出 `ImageLayout` | `GATE` | 重试 3 次 → `NEEDS_REVIEW` |
| `GATE` | `ImageLayout` | `containsChinese && conf ≥ 0.85` | `TRANSLATE` | `SKIPPED`（无中文，短路） |
| `TRANSLATE` | `layout × Lang[]` | 纯文本 LLM 批量翻译，术语表 + 长度约束 | `RENDER` | 语种级重试 → 该语种 `DEGRADED` |
| `RENDER` | 原图 + 译文 | 擦除 + 自适应贴字 + 编码 → 上传新 key | `QC` | `NEEDS_REVIEW`（溢出/背景不可擦） |
| `QC` | 新图 | 多模态回灌：残留中文？溢出？遮挡？错译？ | `PUBLISH` | 重试 1 次 → `NEEDS_REVIEW` |
| `PUBLISH` | 结果清单 | 写多语言图片表 / 发回调 / 记审计 | `DONE` | 死信队列 |

状态持久化到 DB（或 Redis），每个状态可重入；重复消息靠幂等键直接返回既有结果。

### 4.3 Tool 清单

| Tool | 签名 | 说明 |
|---|---|---|
| `analyzeLayout` | `(imageId) → layoutJson` | 动作①。多模态调用，输出严格 JSON |
| `translateLayout` | `(layoutJson, lang) → translatedJson` | 动作②前半。纯文本 LLM，跨语种并行 |
| `redrawImage` | `(imageId, layoutJson, translatedJson, lang) → objectKey` | 动作②后半。确定性 Java 合成 |
| `qcImage` | `(imageId, lang, objectKey) → qcJson` | 新图回灌多模态质检 |

> Tool 参数只传 `imageId` / JSON 字符串，图片 bytes 放 `ImageContext`（并发安全的 Map 或对象存储），避免把二进制塞进 LLM 上下文。

### 4.4 视觉提示词要点

- 只输出 JSON，禁止 Markdown 代码块与解释文字；后处理用 `Json` 解析 + Schema 校验兜底（不同厂商结构化输出 API 不稳，提示词约束是最后一道保险）。
- 坐标用 **0–1000 归一化** `[x1,y1,x2,y2]`，避免模型对像素尺寸估计偏差；Java 侧还原。
- 必填字段：`containsChinese`、`confidence`、`boxes[]`，每个 box 含 `id / bbox / text / bgType(SOLID|GRADIENT|TEXTURE|COMPLEX) / textColorHex / align / fontSizePx / erasureSafe / isComplianceText / ocrConfidence`。
- `erasureSafe=false` 或 `isComplianceText=true` → 直接 `NEEDS_REVIEW`，不进重绘。
- 明确「繁体中文也算中文」，但目标为 zh-TW 时保留字形转换而非删除。

---

## 5. 多模态 AI 模型处理

### 5.1 四类调用，成本从高到低隔离

| 调用 | 模型 | 频次 | 缓存 |
|---|---|---|---|
| ① 版面分析 / 中文判定 | 视觉大模型（Qwen-VL / 混元 Vision / GPT-4o 级） | 1 次/图 | ✅ 按 `imageHash + promptVer + modelVer`，**语言无关** |
| ② 翻译 | 中小文本 LLM | N 次/图（N=目标语种数） | ✅ 按 `原文 hash + lang + 术语表版本` |
| ③ 新图质检 | 同 ① 或更小视觉模型 | N 次/图，可抽样 | 否 |
| ④ inpainting 兜底 | 图像编辑模型 | 仅 `bgType=COMPLEX` | 否 |

**关键优化**：`GATE` 短路率 `s`（不含中文图片占比，国际商品通常 50%+）直接砍掉 ②③④ 的全部开销。有效成本 `∝ (1-s)`。

### 5.2 结构化输出样例

```json
{
  "containsChinese": true,
  "confidence": 0.96,
  "imageDesc": "白底耳机主图，右上角红色促销角标",
  "boxes": [
    {
      "id": "b1", "bbox": [712, 40, 968, 132], "text": "限时直降200元",
      "bgType": "SOLID", "textColorHex": "#FFFFFF", "align": "CENTER",
      "fontSizePx": 44, "erasureSafe": true, "isComplianceText": false,
      "ocrConfidence": 0.94
    },
    {
      "id": "b2", "bbox": [40, 880, 420, 930], "text": "执行标准 GB/T 14471",
      "bgType": "SOLID", "textColorHex": "#333333", "align": "LEFT",
      "fontSizePx": 22, "erasureSafe": true, "isComplianceText": true,
      "ocrConfidence": 0.91
    }
  ]
}
```

`b2` 命中合规红线 → 整图转人工，但 `b1` 的译文仍可预生成并存草稿，人工确认后直接出图。

### 5.3 五语种矩阵（重绘参数由这里驱动）

| 语种 | code | 长度膨胀 | 字体族 | 断行规则 | 特殊处理 |
|---|---|---|---|---|---|
| 英文 | `en` | 1.15–1.30 | Noto Sans / Arial | 单词边界 | 全大写促销语保留；货币符号按站点 |
| 俄文 | `ru` | **1.30–1.50** | Noto Sans (Cyrillic) | 单词 / 连字符 | 最长，最容易溢出，优先触发缩字号 |
| 韩文 | `ko` | 0.85–1.00 | Noto Sans KR | 音节块 | 敬语体统一，品牌名不译 |
| 日文 | `ja` | 0.80–0.95 | Noto Sans JP | 按字符（无空格） | 促销词本地化（「包邮」→「送料無料」） |
| 繁体中文 | `zh-TW` | 1.00 | Noto Sans TC | 按字符 | **简→繁 + 词表**，不是翻译；质检查残留简体字 |

术语表：品牌名、型号、认证名、单位、SKU 编码一律不译；由 `attributes` + 全局词表注入翻译提示词，并在后处理做一次字符串校验（不译词必须原样出现）。

### 5.4 Provider 可插拔

`MultimodalClient` 自定义接口（见源码），**不把厂商 API 硬绑进 LangChain4j**。原因：各家的结构化输出、图像编辑、base64/URL 传图差异极大，框架抽象覆盖不住；LangChain4j 只承担 Agent/Tool/记忆层。换模型 = 换一个实现类，编排层零改动。

> **已确认落地方向：阿里百炼（DashScope）+ LangChain4j。** 视觉走百炼 OpenAI 兼容模式配
> `OpenAiChatModel` + Qwen3-VL-Plus；`langchain4j-community-dashscope` 的 `QwenChatModel`
> 只承担纯文本。坐标系偏差、`json_schema` 在图像输入下降级等坑见
> `docs/阿里百炼对接确认与落地方案.md`，对应校验代码 `adapter/BailianLayoutValidator.java`。

**Spring AI 等价映射**（若选 Spring AI 分支）：

| LangChain4j | Spring AI |
|---|---|
| `@AiService` / `AiServices.builder()` | `ChatClient` + `@Tool` / `MethodToolCallbackProvider` |
| `@Tool` | `@Tool` / `FunctionCallback` |
| `ChatLanguageModel` | `ChatModel` |
| `UserMessage(ImageContent, TextContent)` | `UserMessage` + `Media(MimeType, Resource)` |
| `.tools(toolObj)` | `.defaultTools(...)` / `.tools(...)` |
| `ChatMemory` | `ChatMemory` / `MessageWindowChatMemory` |

---

## 6. 图像重绘算法（核心工程点）

```
bbox1000 → 像素矩形 → 外扩 2~4px → 背景修复 → 字体自适应 → 换行 → 描边/阴影 → 编码上传
```

1. **坐标还原**：`px = round(v / 1000 * width)`，长宽分别换算；`TreeMap` 按 y 排序保证渲染顺序稳定。
2. **背景修复按 `bgType` 分策略**：
   - `SOLID`：取 bbox 外环 3px 像素的**中位数**（比均值抗噪）填充。
   - `GRADIENT`：上下/左右边缘线性插值逐行填充。
   - `TEXTURE`：OpenCV `inpaint(Telea)`（Java 侧通过 opencv 依赖或独立图像微服务）。
   - `COMPLEX`：转生成式 inpainting 模型兜底，或直接 `NEEDS_REVIEW`（默认，避免改坏商品主体）。
3. **字号自适应**：初值 `原 fontSizePx × 0.85`，用 `FontMetrics` 测量，**二分搜索**最大可容纳字号；允许向下缩到 `0.55×`，向上不超过 `1.05×`。俄文膨胀大，实际多数落在 `0.6–0.75×`。
4. **换行**：`en/ru` 按空格/连字符断词，`ja/ko/zh-TW` 按字符断；行高 1.15，继承原 `align`；`textColorHex` 用模型给值，缺失时采样原文字像素主色。
5. **溢出检测**：渲染后实际占用超出 `bbox × 1.08` 判失败 → 降字号重试 → 仍失败标 `NEEDS_REVIEW`，**不硬裁切**。
6. **编码**：沿用原格式；`PNG` 保留透明通道，JPEG 用 0.92 质量；可选额外产出 WebP 供 CDN。
7. **可读性**：文字描边/半透明底板可选开启（模型给 `needsContrastBoost`），防止译文压在商品图上糊掉。

---

## 7. 幂等、缓存、并发、限流

- **幂等键**：`sha256(bytes) : lang : layoutPromptVer : visionModelVer : transModelVer : renderVer : glossaryVer`
- **两级缓存**：
  - L1 `ImageLayout`（语言无关，5 语种共享，命中率最高）→ Caffeine / Redis，TTL 30d
  - L2 最终 `objectKey`（按幂等键）→ 重复消息直接返回，不重跑
- **并行**：图片级 `CompletableFuture` 并行；单图内 5 语种并行 fan-out；**两级 `Semaphore` 隔离**（图片并发 / 模型 QPS），模型侧再叠令牌桶限流，避免把供应商 TPM 打爆。
- **版本化**：任何提示词 / 模型 / 渲染算法版本变更都进幂等键 → 自动全量重算或按灰度比例重算，不会新旧结果混用。

---

## 8. 失败与降级矩阵

| 场景 | 行为 | 用户可见结果 |
|---|---|---|
| 图片下载失败 / 超限 | 单图跳过，记 warning | 该图保留原图，其余正常 |
| 视觉模型超时 / 限流 | 指数退避 + jitter 重试 3 次 | 成功或转 `NEEDS_REVIEW` |
| `confidence < 0.85` | 不短路也不自动出图 | 人工复核台，附模型输出 JSON |
| 判定不含中文 | **短路** | `SKIPPED`，复用原图 URL |
| 翻译模型失败（某语种） | 该语种独立重试，不影响其他语种 | 4 语种成功 1 语种 `DEGRADED`，可补跑 |
| 背景 `COMPLEX` / `erasureSafe=false` | **不处理**（2026-12-01 拍板，不采购 inpainting） | `UNTOUCHED`，原图 URL 原样返回，不擦除/不翻译/不转人工 |
| 译文溢出且缩字号无效 | 不裁切 | `NEEDS_REVIEW`，附版面草图 |
| QC 检出残留中文 | 自动重试 1 次（收紧擦除区域） | 仍失败转人工 |
| 命中**非法文字清单** | 翻译前整图拦截 + 结构化打标 | `BLOCKED`，`complianceHits` 交运营判断（法务/运营队列） |
| 模型 `compliance=true`（法定标注） | 默认**不拦**，可用开关启用 | 开启 `iloc.compliance.use-model-flag` 后也转 `BLOCKED` |
| 对象存储上传失败 | 幂等重试 | 死信队列 + 告警 |

**全局降级开关**：`mode=TRANSLATE_ONLY` 可一键退回「只出译文 JSON 不出新图」，在图像编辑模型不可用时保证主链路不断。

---

## 9. 可观测与成本

**指标**：每阶段 P50/P95 耗时、视觉/翻译/质检 token 与费用、`GATE` 短路率、缓存命中率、`NEEDS_REVIEW` 率（按语种/按 `bgType` 下钻）、QC 残留中文检出率、每图平均文字框数。全链路 `traceId` 贯穿商品 → 图 → 语种 → 框。

**成本公式**（`s` = 短路率，`N` = 目标语种数，`p` = 质检抽样率）：

```
C ≈ Nimg × (1-s) × [ C_vision + N × C_trans + N × C_render(≈0) + N × p × C_qc ]
```

`C_render` 是纯 CPU，忽略不计；所以**降本三板斧**：提高短路判定准确率（把明显无中文的图用廉价 OCR/规则先筛掉）、layout 缓存跨商品复用、质检按比例抽样而非全量。

---

## 10. 对外接口

```
POST /api/v1/products/{productId}/image-localization
{ "product": {...}, "targetLangs": ["en","ru","ko","ja","zh-TW"],
  "mode": "REDRAW", "callbackUrl": "https://..." }
→ 202 { "taskId": "iloc_20261130_xxx" }

GET  /api/v1/tasks/{taskId}
```

```json
{
  "taskId": "iloc_20261130_xxx",
  "status": "DONE_WITH_WARNINGS",
  "images": [
    {
      "imageId": "im_01", "sha256": "9f2c...", "containsChinese": true,
      "outputs": {
        "en":    {"url": "https://cdn.../iloc/SKU-88231/9f2c.../en_v3.webp",    "qcScore": 0.97},
        "ru":    {"url": "https://cdn.../iloc/SKU-88231/9f2c.../ru_v3.webp",    "qcScore": 0.91},
        "zh-TW": {"url": "https://cdn.../iloc/SKU-88231/9f2c.../zh-TW_v3.webp", "qcScore": 0.98}
      }
    },
    { "imageId": "im_03", "containsChinese": false, "status": "SKIPPED", "originalUrl": "..." }
  ],
  "warnings": ["im_02 命中合规文字，已转人工复核"],
  "cost": {"visionCalls": 2, "translateCalls": 10, "qcCalls": 15, "estimatedUsd": 0.084}
}
```

---

## 11. Java 工程结构

```
src/main/java/com/acme/iloc/
├── model/Models.java                      # Lang 枚举 + 全部 record（单文件聚合，便于概要阅读）
├── model/MultimodalClient.java             # 可插拔模型接口
├── parse/ProductPayloadParser.java         # 商品 JSON 解析 / 下载 / SSRF 防护 / hash
├── adapter/LangChain4jMultimodalClient.java# ChatLanguageModel + ImageContent 适配
├── agent/LocalizationAgent.java            # @AiService 节点内决策
├── agent/LocalizationTools.java            # @Tool ×4
├── render/ImageRedrawService.java         # 擦除 + 自适应贴字（核心算法）
├── orchestrator/ImageLocalizationOrchestrator.java  # 状态机 / 并行 / 幂等 / 降级
└── config/AgentConfig.java                 # AiServices.builder(...).tools(...) 装配
```

**依赖片段**（版本按实际 BOM 锁定）：

```xml
<dependency>
  <groupId>dev.langchain4j</groupId><artifactId>langchain4j-spring-boot-starter</artifactId>
</dependency>
<dependency>
  <groupId>dev.langchain4j</groupId><artifactId>langchain4j-open-ai-spring-boot-starter</artifactId>
</dependency>
<dependency><groupId>com.fasterxml.jackson.core</groupId><artifactId>jackson-databind</artifactId></dependency>
<dependency><groupId>com.github.ben-manes.caffeine</groupId><artifactId>caffeine</artifactId></dependency>
<!-- 可选：OpenCV Java 绑定，用于 TEXTURE 背景修复 -->
```

---

## 12. 待拍板（不猜，先列出来）

> **2026-12-01 拍板结果**：见 `上线决策项说明与建议方案.md` §0.1 —— 命名不修改；
> 复杂背景不处理且不采购 inpainting；合规口径改为「非法文字拦截 + 打标」；
> 保持全量 5 语种；人工复核台走 DB + MyBatis，且**存储已默认切 DB**（`人工复核台设计方案_MyBatis.md` §6）。
> 灰度与回滚仍待与商品系统对齐。**本节保留原始清单仅作出处，下面的「建议」已被拍板结论覆盖。**

1. **复杂背景占比**：若 `bgType=COMPLEX` 超过 15%，需要采购图像 inpainting 模型并做效果评测；否则人工兜底更划算。
2. **合规文字范围**：哪些文案算「合规标签」必须由法务给清单，目前默认全部拦截。
3. **字体版权**：Noto 系列 OFL 可商用，但需确认线上环境字体文件随镜像分发合规。
4. **全量 5 语种 vs 按需生成**：建议按站点实际投放语种按需生成，成本直接除以 5。
5. **人工复核台**：本期是否交付？`NEEDS_REVIEW` 没有承接方会积压，这是最容易烂尾的一环。
6. **发布灰度**：新图先写多语言副本，线上切换比例由商品系统控制，本 Agent 不直接改线上主图。
7. **图像编辑模型采购**：若选 Spring AI 分支，需确认其 `Media` 输出通道是否支持图像编辑（多数版本只支持输入），可能需要独立 HTTP 适配。
