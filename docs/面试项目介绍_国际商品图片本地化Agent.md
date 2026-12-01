# 面试项目介绍：国际商品图片中文本地化 Agent（iloc-image）

> **用途**：面试口述稿 + 追问预案。视角是「我主导设计并落地了这个项目」。
> **工程**：`/Users/ethankane/workspace/iloc-image` ｜ JDK 21 / Spring Boot 3.5.16 / LangChain4j 1.24.1 / 阿里百炼 Qwen3-VL / MyBatis + MySQL 8
> **状态口径（务必如实说）**：**可运行的完整工程 + 本地端到端验证通过；尚未生产上线，没有线上流量数据**。面试官问「上线了吗 / QPS 多少」，直接答没有，然后讲清还差什么（见 §9）。
> **配套看板**：`docs/面试项目介绍_看板.html`（可投屏 / 可打印）

---

## 0. 先背下来：30 秒电梯版

> 「我做的是一个**跨境电商商品图的中文本地化 Agent**。业务问题是：国内商品图里带中文营销文案，投到英/俄/韩/日/繁中站点前要人工把中文擦掉、换成对应语种，一图五版，成本高还容易碰到广告法禁用词和法定标注。
>
> 我的核心判断是**不做一个端到端吐图的生成式 Agent，也不做自由循环的 ReAct**，而是『**Java 状态机做骨架，LLM 只在边界节点做决策**』：一次多模态版面分析（语言无关、可缓存）→ N 次纯文本翻译 → N 次**确定性 Java 重绘**。这样成本可控、译文出图前可审、像素结果可复现可回滚。
>
> 我在链路里加了**非法文字规则拦截 GATE**、**bbox 坐标归一化校验**、**版本号进幂等键**和**落 MySQL 的人工复核台**。目前 30 个源文件、22 个测试全绿，5 个零密钥场景实跑通过，本机 MySQL 6 张表已建并验证真实写入。」

**30 秒版的三个记忆锚点**：`半自主 Agent`（不是 ReAct）、`三段解耦`（不是端到端生成）、`确定性重绘`（不是 inpainting）。

---

## 1. 业务：我在解决什么问题

### 1.1 场景与用户

| 项 | 内容 |
|---|---|
| 业务场景 | 国内商品图（主图 / 详情图 / SKU 图）带中文促销文案，要投放到 `en / ru / ko / ja / zh-TW` 五个语种的海外站点 |
| 上游 | 商品系统给出商品 JSON + 图片 URL 列表（`images[]` / `imageUrls[]`） |
| 下游 | 每图 × 每语种一张**新图** + 结果清单 + 质检报告；**原图永不覆盖、永不删除** |
| 使用方 | 商品运营（出图）、法务/合规（禁用词与法定标注）、站点投放（切图） |
| 现状痛点 | 人工修图按「图 × 语种」线性扩张；文案散在像素里，改一次要重画五张；禁用词和成分表被机翻会变成合规事故；出错没有可回滚的中间产物 |

### 1.2 两个业务动作（我在需求阶段先把需求收敛成两句）

| 业务动作 | 对应链路 | 我的设计要点 |
|---|---|---|
| ① 识别图片是否含中文 | `VISION → GATE` | 一次多模态调用同时产出「是否含中文 + 置信度 + 每个中文框的 bbox、原文、背景类型、颜色、字号」。**判定无中文立即短路，零翻译零重绘**——这是全链路最大的省钱点 |
| ② 含中文的图，翻译并生成新图 | `TRANSLATE → RENDER → QC` | 复用 ① 的 bbox 和原文，不重复做视觉；译文是结构化 JSON，出图前可人工改、可过法务、可回滚 |

一句话：**① 的输出就是 ② 的输入，一次调用喂两个动作**，但我对外仍保留独立 Tool 语义，方便单独重试和独立计费。

### 1.3 业务红线（这部分最能体现「不是玩具」）

1. **法定标注不能机翻/擦除** —— 成分表、执行标准、警示语、生产日期、认证标识。
2. **广告法绝对化用语、功效承诺、禁限售暗示不能自动出图** —— 机翻后会放大风险，且不同站点规则不同。
3. **品牌名 / 型号 / SKU / 认证编号 / 数字单位不译** —— 术语表硬约束，译不出来就拒绝放行。
4. **文字压在商品主体、人脸、Logo、复杂花纹上不处理** —— 擦除会毁图，电商图不可接受。
5. **`zh-TW` 不是翻译** —— 简→繁 + 台湾地区用语本地化（「包邮」→「免運」），质检项也从「是否残留中文」改成「是否残留简体字」。

> **面试讲法**：这几条不是我拍脑袋定的技术约束，是和商品/法务/运营对齐后的**业务口径**。我在设计里把它们做成了 `GATE` 的显式分支和状态枚举（`BLOCKED` / `UNTOUCHED` / `SKIPPED`），而不是散落在 if-else 里。

---

## 2. Agent 方向：我为什么这么设计（核心加分段）

### 2.1 结论先行

**做成「状态机做骨架 + LLM 在节点内做决策」的半自主 Agent，链路三段解耦：1 次多模态版面分析 → N 次纯文本翻译 → N 次确定性图像重绘。**

### 2.2 三个被我否掉的方案

| 候选方案 | 否掉的理由 |
|---|---|
| 端到端多模态生成，一句话让模型吐新图 | ① 5 语种 = 5 次最贵的图像生成调用；② 译文埋进像素，错了只能整图重画，无法人工改文案；③ 生成会改坏 Logo / 模特 / 法定标签，输出不可复现，没法灰度回滚 |
| 无限循环的 ReAct / 让模型自己规划流程 | 生产链路要**可预测的顺序、并行度、重试、幂等、限流**。翻译和重绘都是**有计费、有副作用**的动作，交给模型自由循环可能出现「同一张图重画五次」或成本失控 |
| 把规则判断交给模型（让模型判合规/置信度） | 合规判断要 100% 可举证的确定性，「模型说没问题」在法务面前不成立；而且规则判断本来可以不花一分钱 |

### 2.3 我的 Agent 形态：Supervisor + 只读工具

```
Supervisor = ImageLocalizationOrchestrator（Java 状态机，硬编码，不调模型）
   ├── 顺序 / 并行度 / 重试 / 幂等 / 限流 / 降级：全部在这里，不交给 LLM
   ├── LocalizationAgent（LangChain4j @AiService）：只在边界节点做决策
   │     └─ 决策空间收敛成 4 个枚举：PROCEED / RETRY / NEEDS_REVIEW / SKIP
   │     └─ 只挂 readOnlyView()：analyzeLayout / qcImage 两个只读工具
   └── LocalizationTools（@Tool ×4）：真正干活的副作用工具
         analyzeLayout / translateLayout / redrawImage / qcImage
         └─ 翻译、重绘只由状态机按固定顺序调用，LLM 无权触发
```

**四个能讲出深度的设计点**：

- **工具权限分级**：`@AiService` 只注册 `tools.readOnlyView()`。为什么？因为 `translateLayout` 和 `redrawImage` 会花钱、会写对象存储，属于副作用动作。把「读」和「写」拆成两个视图，是我对 Agent 安全边界的处理，不是随手写的。
- **决策空间收敛**：LLM 只能输出一个固定 JSON `{"decision":"...","reason":"20字以内"}`，`decide()` 解析失败或模型不可用一律返回 `NEEDS_REVIEW`，**绝不静默放行**。这叫 fail-closed。
- **工具参数不传二进制**：Tool 参数只有 `imageId` / JSON 字符串，图片 bytes 走 `ImageStore` 按 id 取。把图片 base64 塞进 LLM 上下文 / 工具调用历史，是 token 和序列化的双重灾难。
- **异常处理不外泄**：显式配置 `ToolExecutionErrorHandler.failInvocationUnlessVisibleToLlm()`，避免工具异常原文（文件路径 / SQL / 内部服务信息）被发给模型厂商；异常由编排层 catch 后转人工。

> **一句话收口**：这个项目我做的不是「提示词工程」，是 **Agent 工程化**——把不确定性收敛到几个可枚举、可审计、可降级的节点里。

### 2.4 成本模型（面试官很爱问）

按**模型调用次数**口径，一张含中文的图、5 语种全量：

| 环节 | 调用次数 | 模型 |
|---|---|---|
| 版面分析 | **1 次/图** | `qwen3-vl-plus`（贵，但语言无关，5 语种共享 + 缓存复用） |
| 翻译 | **4 次/图** | `qwen-plus`（纯文本，便宜）；`zh-TW` 走简→繁分支，**0 次模型调用** |
| 重绘 | **0 次** | Java AWT 确定性合成 |
| 质检 | 5 次/图（可按需采样） | `qwen3-vl-plus` 回灌新图 |
| GATE 短路（无中文 / 非法 / 复杂背景） | 视觉 1 次，其余 **0** | 短路率直接决定单位成本 |

我对外讲成本不讲「降低了百分之多少」（没有线上数据），只讲**结构性省钱点**：版面缓存复用、短路、纯文本模型替代视觉模型、重绘零调用、繁中不调模型。

---

## 3. 链路与状态机

### 3.1 全链路

```
INGEST → VISION → GATE ─┬─ ① 命中非法文字清单 → BLOCKED（不翻译/不重绘，打标 + 复核留痕）
                        ├─ ② 无中文           → SKIPPED（原图复用，零下游调用）
                        ├─ ③ 复杂背景/不可擦除 → UNTOUCHED（不处理，原图复用，仅留痕）
                        ├─ ④ 低置信 < 0.85    → Agent 决策 RETRY / NEEDS_REVIEW
                        └─ ⑤ 正常             → TRANSLATE(语种级 fan-out)
                                                  → RENDER → QC(score ≥ 0.80)
                                                  → PUBLISH → DONE
任意节点异常 → 重试(3 次, 退避+jitter) → NEEDS_REVIEW / DEGRADED → ReviewSink(MySQL)
```

**GATE 的分支优先级是我特意排的**：合规拦截 > 无中文 > 复杂背景 > 低置信 > 正常。因为「命中禁用词」是法律口径，必须最早、最便宜、最确定地挡住；把它放在翻译之后就晚了。

### 3.2 状态与失败出口

| 状态 | 含义 | 是否出图 | 是否进复核台 |
|---|---|---|---|
| `REDRAWN` / `DONE` | 正常产出 | 是 | 否 |
| `SKIPPED` | 无中文，原图复用 | 否 | 否 |
| `UNTOUCHED` | 复杂背景，按业务口径不处理 | 否 | 留痕，`ARCHIVED` / `queue=NONE` |
| `BLOCKED` | 命中非法文字清单 | 否 | `PENDING` / `LEGAL` / `HIGH` |
| `NEEDS_REVIEW` | 低置信 / QC 不过 / 渲染溢出 | 可能有 | `PENDING` / `OPS` |
| `DEGRADED` | 翻译失败或降级开关只出译文 | 否（可只给译文 JSON） | `PENDING` |
| `FAILED` | 整包解析失败 / 图片级任务异常 | 否 | `PENDING` / `HIGH` |

### 3.3 隔离与降级（生产链路和 Demo 的分界线）

- **两层 fan-out**：图片级并行 + 语种级并行，单张图、单语种失败不影响其他结果；`warnings` / `complianceHits` 用 `synchronizedList` 保证线程安全。
- **两层信号量**：图片级 8、模型级 16，防止打爆供应商 TPM；独立 `triggerPool`（4 线程）避免与 `ilocPool` 嵌套 `supplyAsync + join` 造成线程饥饿。
- **重试**：3 次指数退避 `200 × 2^(i-1) + jitter(0~80ms)`；QC 失败让 Agent 决策一次 `RETRY`，二次仍失败转 `NEEDS_REVIEW`。
- **DB 是旁路**：复核台写失败只记 warning，不拖垮主链路；查询接口在 DB 不可达时返回 **503** 而不是空数组（不能让运营误以为「没有待办」）；`/actuator/health` 关掉 DB 健康检查，Hikari `minimum-idle=0`。

---

## 4. 工程难点：问题 → 我的做法 → 为什么（面试主战场）

### 难点 1｜百炼 Qwen-VL 的 bbox 坐标系不可信

- **问题**：文档声明 `bbox_2d` 是 0–1000 归一化，但 Qwen2.5-VL 给绝对像素，百炼上还有 Qwen3-VL 返回 >1000 的实测报告；坐标基准可能是「模型内部缩放 / patch 对齐后的图」，大图一缩放就漂移。带着错误坐标去重绘 = 擦错位置。
- **我的做法**：调用前 `fitInputSize()` 等比缩到 ≤ 1024×1024 并**按 28 像素对齐**（Qwen-VL 的 patch 单位），主动避免触发模型内部 resize；拿到结果后用 `AUTO` 判定坐标系（出现 >1000 视为像素），统一强制归一到 0–1000，再做范围、几何（`x2>x1`）、自洽性（`containsChinese=true` 必须有框；`false` 却给了框就清空）、极小框（面积 < 4，多半是幻觉）校验；**不合格直接抛异常，绝不带病进重绘**。渲染时 `TextBox.toPixels(原图w, 原图h)` 用归一化坐标还原到原图像素。
- **为什么**：模型看的是规整图，重绘用的是原图，归一化坐标是尺度无关的唯一契约。

### 难点 2｜结构化输出不能只信厂商

- 三重保险：提示词里写死 JSON schema + 明确「禁止 Markdown 代码块」→ `stripCodeFence()` 兜底剥 ```json → Jackson 反序列化 + Java 侧业务校验。
- 百炼侧细节：`responseFormat("json_object")`（要求提示词含 "JSON" 字样）、视觉结构化输出**不开 `enable_thinking`**、**不设 `max_tokens` 截断**（会产出半截非法 JSON）、`base-url` 必须可配置（国内通用 / 北京 / 新加坡 workspace 地址不同且 Key 不通用）、视觉模型锁快照版本避免升级导致坐标漂移。
- 装配路径：百炼 **OpenAI 兼容模式 + LangChain4j `OpenAiChatModel`**；没选 `langchain4j-community-dashscope` 的 `QwenChatModel` 扛 `ImageContent`，因为那个模块基于 DashScope Java SDK，多模态支持没有实证。上层用自研 `MultimodalClient` 接口隔离，换 Spring AI 只改适配类，`Agent` / 编排层一行不动。

### 难点 3｜「擦掉中文再把五种语言贴回去」才是最硬的环节

`ImageRedrawService` 是全链路**唯一确定性**环节，不调生成模型、只改文字框矩形内的像素：

| 子问题 | 我的实现 |
|---|---|
| 纯色底擦除 | 取 bbox 外环 3px 像素 **RGB 中位数**填充（中位数比均值抗噪点、抗描边残留） |
| 渐变底擦除 | 上下边缘逐列线性插值填充 |
| 纹理/复杂底 | 直接抛 `UnrenderableBackgroundException` → GATE 已提前挡成 `UNTOUCHED`，双保险 |
| 译文膨胀（俄文常长 30%~50%） | **二分搜索最大可容纳字号**，下界 = 原字号 × 0.50；`en/ru` 按空格断词，`ja/ko/zh-TW` 按字符断行；溢出容差 1.08；最小字号仍放不下抛 `TextOverflowException` 转人工，**绝不硬裁切** |
| 可读性 | 按 `align` 对齐、`needsContrastBoost` 加半透明衬底、细描边防同色糊掉 |
| 稳定性 | 多框按 y 排序保证渲染顺序稳定（幂等）；字体缺失回退 SansSerif；JPEG 先合成白底避免 alpha 黑块 |
| 语种差异 | `Lang` 枚举带膨胀系数 / 字体族 / 断词策略 / `convertOnly`，`zh-TW` 走简→繁 + 词表，不调翻译模型 |

> **金句**：模型只负责给「译文文本」，**排版的最终权威是 Java 侧**（模型给的字号只当初值）。这是我敢把结果发出去的原因——可单测、可复现、可回滚。

### 难点 4｜幂等与版本化资产

- 幂等键 `sha256(bytes) : lang : versions`，其中 `versions = layout-v4/trans-v3/qc-v1 : render-v3 : glossary-v1 : compliance-v1`。
- **提示词、渲染器、术语表、合规规则清单的版本号全部进 key**：法务改一个禁用词、我改一个提示词字，都会自动触发重算，绝不出现新旧结果混用。
- 两级缓存：L1 语言无关 `layoutCache`（5 语种共享一次视觉调用）、L2 `results`（按幂等键）；强制重算入口 `invalidateResults()` + `invalidateLayoutCache()` 成对清理，对应生产里「模型/词表升版后批量重算」的运营能力。
- 触发层还有一层业务幂等：`dedupKey`（不传就按 `商品JSON + 语种 + 重绘开关` 算 SHA-256 前 24 位），MQ 重复投递 / 上游重试不会二次计费。

### 难点 5｜安全与信息泄露

- **SSRF**：`ProductPayloadParser` 强制 `https` + 精确 host 白名单（不支持通配符，故意的）+ `followRedirects(NEVER)` 防重定向到内网 + 10 MB / 4096 px / `Content-Type: image/*` / 连接 3s、请求 8s 双超时；单图失败隔离记 warning，整包解析失败才 `FAILED`。
- **路径穿越**：`objectKey` 含上游可控的 `imageId`，落盘前 `safeResolve()` 校验 `normalize()` 后必须 `startsWith(root)`。
- **凭据**：API Key、DB 账号密码全部走 `ILOC_*` 环境变量，yml / pom 不含真实凭据；`/review/config` 只回显去掉查询串的 DB 目标，不回显账号密码。
- **成品可访问**：`ImageStore.urlFor()` 抽象替换假 CDN 地址，本地实现落 `out/iloc/<imageId>/<sha12>/<lang>_v3.png` 并返回 `file://` 绝对路径，原图留档 `out/source/`；生产换 OSS/S3 只换实现类。

### 难点 6｜框架版本适配（真实踩坑，讲出来很真）

LangChain4j 1.24.1 里 `ChatLanguageModel` 已删除 → `ChatModel`；`chatLanguageModel()` → `chatModel()`；`ChatResponse` 换包；Jackson 2.21 起 `fields()` → `properties()`。我把这些差异**收敛在适配类的一个 `call()` 私有方法 + `BailianConfig` 两个 bean**里，升级框架不扩散到 Agent / 编排层。另外：
- `ComplianceInterceptor` 双构造器导致 Spring 启动失败 → 加 `@Autowired`，并由 `ApplicationSmokeTest` 上下文冒烟测试兜住；
- `@MapperScan` 不加 `annotationClass = Mapper.class` 会把同包的 `ReviewSink` 也注册成 Mapper 代理，造成注入歧义；
- `ImageStatus`（业务终态）必须映射成复核台工作流状态：不映射的话 `SELECT ... WHERE status='PENDING'` 永远查不到记录；
- `ON DUPLICATE KEY UPDATE` 里曾写 `updated_at = VALUES(updated_at)`（列不存在），修成 `VALUES(created_at)`。

---

## 5. 合规 + 人工闭环（业务味最重，别只讲技术）

### 5.1 非法文字拦截 GATE

- **位置**：`VISION` 之后、`TRANSLATE` 之前，命中即整图 `BLOCKED`，**不翻译、不重绘、不发布**，原图 URL 原样返回，不产生一分模型费用。
- **实现**：纯 Java 规则匹配（`compliance-rules.json`，`compliance-v1`，5 条规则 4 条启用：广告法绝对化用语 / 虚假宣传功效承诺 / 限售禁售暗示 / 平台敏感营销 / 自定义正则示例），不受模型幻觉影响。匹配前做**全角转半角 + 去空白 + 小写归一**，防「最 好」「ＢＥＳＴ」绕过。
- **打标**：输出 `ComplianceHit(imageId, boxId, text, ruleId, category, matchedTerm, action, reason, suggestion, basis, source, rulesVersion)`。运营看到的不是「系统拦了」，而是「哪个框、哪个词、哪条规则、依据是什么、建议怎么改」。
- **分派**：有 `BLOCK` 命中 → `LEGAL` 队列 / `HIGH` 风险 / SLA 24h；仅 `REVIEW` → `OPS` / 48h。
- 模型侧 `compliance=true` 标记默认**不启用**（`use-model-flag=false`）：法定标注由规则清单和法务负责，不让模型自由裁量。

### 5.2 人工复核台（DB + MyBatis，默认启用）

- 抽象 `ReviewSink`，`db`（默认）/`memory`（仅本地排障）两实现；`DbReviewSink.record()` 加 `@Transactional`，**主记录 + 打标明细同成功同失败**，否则会出现「有复核任务但没有命中依据」。
- MySQL `iloc_review` 库 6 张表：`iloc_task`、`iloc_dedup`、`iloc_review_task`、`iloc_review_asset`、`iloc_compliance_hit`、`iloc_review_action`；utf8mb4（原文含西里尔 / 假名 / 谚文）、时间统一 BIGINT 毫秒、不做物理删除。
- SQL 细节能讲：`ON DUPLICATE KEY UPDATE ... version = version + 1`、`INSERT IGNORE` 打标去重、`FOR UPDATE SKIP LOCKED` 让多实例复核 Worker 互不阻塞、`version` CAS 审批（影响行数 0 → 409 让前端刷新）、审计表记「谁把哪条从什么状态改成什么」。
- 对外接口：`GET /review/records`、`/review/hits`、`/review/config`；DB 不可达显式 503。

### 5.3 我推动/承接的业务拍板（体现 owner 意识）

| 决策项 | 结论 | 我的落地 |
|---|---|---|
| 命名 | `iloc-image` / `com.acme.iloc` / `iloc.*` 全部锁定不改 | 改名收益为零、要同步改 6 类文件 + 历史文档，纯风险 |
| 复杂背景 | **不采购 inpainting 模型，不处理**，原图复用 | 新增 `UNTOUCHED` 状态，不再产生人工工单（转人工比例账本因此失效） |
| 合规清单 | 新增非法文字拦截模块 + 结构化打标 | `compliance/` 包、`PipelineResult.complianceHits`、`/review/hits` |
| 语种策略 | **全量 5 语种**，暂不做按需生成 | `langs` 默认值不变 |
| 复核台存储 | **DB + MyBatis，默认启用** | 主依赖 + 6 表 DDL + `DbReviewSink` + Mapper XML |
| 灰度与回滚 | **仍待与商品系统对齐**（未拍板） | 保留新 key、不覆盖原图，天然支持 A/B 与回滚 |

> **面试讲法**：这 6 项本质是「谁接、按什么规则接、放多少量、出事怎么退」的**业务口径**，工程侧不能自己猜。我把代码先按最保守假设写完（拿不准的一律转人工，绝不静默放行），再去和业务逐项对齐，所以「没拍板」不阻塞编码，只阻塞上线。

---

## 6. 实现与验证（可量化的成果，一个数字都别编）

### 6.1 工程基线

| 项 | 值 |
|---|---|
| 语言/框架 | JDK 21（record / switch 箭头）、Spring Boot 3.5.16、LangChain4j 1.24.1（BOM 统一版本） |
| 模型 | 阿里百炼 OpenAI 兼容模式；视觉 `qwen3-vl-plus`、文本 `qwen-plus`；`responseFormat("json_object")` |
| 持久化 | MyBatis `mybatis-spring-boot-starter:3.0.4` + `mysql-connector-j`（Boot BOM 管版本）+ Hikari |
| 代码规模 | **30 个 Java 源文件 / 约 3200 行**；`resources` 含 3 个 yml、规则 JSON、DDL、Mapper XML |
| 测试 | **6 个测试类，22/22 通过**（含 Spring 上下文冒烟、GATE 策略、合规归一、状态映射、内存降级、落盘） |
| 构建产物 | 可执行 jar 约 35 MB，内含 MyBatis / MySQL 驱动 / Mapper XML / DDL |
| profile | `mock`（脚本化模型，零密钥跑全链路）/ `bailian`（真模型）；当前 `application.yml` 默认 `bailian`，本地跑 demo 需 `ILOC_PROFILE=mock` |

### 6.2 触发与接口

`POST /api/v1/localization/tasks`（异步 202 + taskId + statusUrl）、`GET /tasks/{id}`、`GET /tasks`、`POST /tasks/sync`、`POST /demo`、`GET /demo/scenarios`、`GET /review/{config,records,hits}`。
四种触发源（HTTP / MQ / 定时任务 / 内部直调）在设计上统一收敛到 `LocalizationTrigger` → `Orchestrator`；**目前已实现 HTTP 异步/同步与内部直调，MQ 消费者和定时任务尚未接线**（复用同一个 `submit()` 门面即可，编排层不用改）。请求体就是上游原始商品 JSON，不额外包一层，MQ 消息体和 HTTP body 是同一份，不需要转换。

### 6.3 实跑验证

- **5 个零密钥场景**（`ScriptedChatModel` + fixture 图，不改生产代码，只换「模型返回值」）：
  `OK`（5 语种 5 张新图；vision 1 次 / text 4 次 / qc 5 次）、`SKIP`（零翻译零重绘）、`QC_FAIL`（RETRY 后仍失败 → `NEEDS_REVIEW`）、`COMPLEX`（`UNTOUCHED`、0 次翻译）、`ILLEGAL`（`BLOCKED` + 结构化打标）。每个案例独立 `out/case-*` 目录，原图与成品都落盘便于对照。
- **真实图片联调**：`img.shetu66.com` 的 750×1000 PNG，实测 200 / `image/png`；过程中修掉了白名单 `Set.of(hosts.split(","))` 留空格 + 重复项抛异常导致启动失败的 bug（改 `trim → filter → Set.copyOf`）。
- **真模型产出可落地**：把「假 CDN 地址」换成 `ImageStore.urlFor()` + `out/` 落盘 + `file://` 绝对路径，并用 `safeResolve()` 防路径穿越。
- **本机 MySQL 端到端写入**：`127.0.0.1:3306 / iloc_review`，6 张 InnoDB 表建成；`/demo?case=illegal&langs=en` → `BLOCKED` + 1 条打标 → `iloc_review_task` 1 行 `PENDING/LEGAL/HIGH`、`iloc_compliance_hit` 1 行 `AD_LAW_ABSOLUTE / 最低价 / BLOCK`；`/review/records` 从 503 变 200。
- **文档与看板**：概要设计、整合方案（唯一编码基线）、启动步骤、触发与验证案例、接口 Case + API Key 手册、上线决策项、复核台 MyBatis 方案、概要看板，共 9 份项目文档（不含本次面试材料），全部与代码同步。

---

## 7. 口述稿（照着练）

### 7.1 3 分钟版（主用）

> 「我讲一个我从 0 到 1 设计并落地的项目：**跨境电商商品图的中文本地化 Agent**。
>
> **先说业务**。国内商品图里带中文促销文案，投到英俄韩日繁中五个站点前要人工擦字换字，一图五版；更麻烦的是文案散在像素里，改一次要重画五张，而广告法禁用词、成分表、警示语一旦被机翻就是合规事故。所以需求我收敛成两个动作：一是判定图里有没有中文，二是含中文的图翻译并生成替换文字后的新图，原图永远不动。
>
> **再说我的核心判断**。我没有做端到端多模态生成，也没让模型自由循环规划。我选的是『**Java 状态机做骨架，LLM 只在边界节点做决策**』的半自主 Agent。三段解耦：一次多模态版面分析，输出是否含中文、置信度和每个中文框的 bbox 与原文，这个结果语言无关、五个语种共享还能缓存；然后 N 次纯文本翻译；最后 N 次**确定性 Java 重绘**。为什么不端到端生成？成本上 5 语种就是 5 次最贵的图像调用；可审性上译文埋进像素，错了只能重画；可控性上生成式 inpainting 会改坏 Logo 和法定标签，电商图不能接受。重绘走纯算法，只改文字框矩形内的像素，可单测、可复现、可回滚。
>
> **Agent 边界我是刻意收窄的**。`@AiService` 只挂两个只读工具，翻译和重绘这种有计费、有副作用的动作只由状态机按固定顺序调；模型决策空间收敛成 PROCEED / RETRY / NEEDS_REVIEW / SKIP 四个枚举，解析失败或模型不可用一律转人工，绝不静默放行。图片二进制走 `ImageStore` 按 imageId 取，不进 LLM 上下文和工具历史。
>
> **几个我比较满意的工程细节**。第一，百炼 Qwen-VL 的 bbox 坐标系文档和实测不一致，我调用前把图按 28 像素对齐规整，拿到结果统一强制归一到 0–1000 再做几何和自洽性校验，非法坐标直接拒绝，绝不带病去重绘。第二，幂等键把图片 sha256、语种、以及提示词/渲染器/术语表/合规规则的版本号全放进去，法务改一个禁用词就自动触发重算，不会新旧结果混用。第三，合规拦截是纯 Java 规则，放在翻译之前的 GATE，命中就整图 BLOCKED，不花模型钱、不受幻觉影响，还输出「哪个框、哪个词、哪条规则、依据、处置建议」的结构化打标，落到 MySQL 复核台分派给法务或运营。
>
> **成果和边界我说清楚**：30 个源文件约 3200 行，22 个测试全绿，5 个零密钥场景实跑通过，本机 MySQL 6 张表已建并验证真实写入。项目**还没有生产上线**，也没跑过线上流量和效果评测集，灰度回滚口径还等商品系统对齐。这一点我不含糊。」

### 7.2 1 分钟版

> 「一个图片中文本地化 Agent：商品图判定中文 → 翻译五语种 → 生成替换文字的新图。我的关键取舍是**不用端到端图像生成、不用自由 ReAct**，而是状态机做骨架、LLM 只在边界做四选一决策，链路拆成 1 次视觉 + N 次纯文本翻译 + N 次确定性 Java 重绘，这样成本、可审、可复现都站得住。链路前置了合规规则 GATE 和 bbox 归一化校验，异常和拿不准的情况统一落 MySQL 人工复核台，版本号进幂等键保证规则改了自动重算。目前工程可运行、22 个测试全绿、5 个场景实跑、DB 写入验证过，但还没上线，灰度口径待定。」

### 7.3 收尾金句（被问「你最大的收获」）

> 「最大的收获是：**在生产场景里，Agent 的价值不在于让模型多自主，而在于把不确定性圈进可枚举、可审计、可降级的边界里**。我把模型的权力收得很紧，换来的是成本可算、结果可复现、合规可举证。」

---

## 8. 高频追问 Q&A（带回答要点）

| # | 追问 | 我的回答要点 |
|---|---|---|
| 1 | 为什么不用端到端多模态生成？ | 三条：成本（5 次最贵调用）、可审（译文埋像素不可改）、可控（会改坏商品主体、不可复现、不能回滚）。重绘是确定性算法，模型只给文本。 |
| 2 | 为什么不做 ReAct / 让 Agent 自己规划？ | 顺序、并行度、重试、幂等、限流必须可预测；翻译/重绘有计费和副作用；决策空间收敛成 4 枚举是刻意的安全边界。这叫 Supervisor，不叫「不够智能」。 |
| 3 | 模型幻觉怎么防？ | 结构化输出三重保险（提示词 + stripFence + Jackson/业务校验）；bbox 强制归一 + 几何/自洽/极小框校验；术语表硬校验（品牌词没原样出现就抛异常）；QC 新图回灌看残留中文/溢出/遮挡；低置信和异常一律转人工。 |
| 4 | bbox 不准怎么办？ | 28 对齐预处理避免内部 resize 漂移；AUTO 识别像素/归一化；超范围、倒置、幻觉小框直接拒绝；`containsChinese=false` 却给框就清空，避免误擦除；渲染前还有 `erasureSafe` 双保险。 |
| 5 | 译文放不下怎么办？ | 二分搜索最大可容纳字号（下界 0.5× 原字号），按语种断词策略换行，容差 1.08；仍放不下抛 `TextOverflowException` 转人工，**不硬裁切、不压字**。俄文膨胀系数 1.45。 |
| 6 | 幂等怎么做？规则改了怎么办？ | `sha256:lang:versions`，versions 含提示词 `layout-v4/trans-v3/qc-v1`、渲染 `render-v3`、词表 `glossary-v1`、规则 `compliance-v1`；任一升版自动重算。两级缓存 + 成对清理；触发层另有 `dedupKey` 防 MQ 重复投递。 |
| 7 | 模型挂了 / 超时怎么办？ | 3 次指数退避 + jitter；模型级信号量限流；节点决策异常 fail-closed 转 `NEEDS_REVIEW`；语种级失败隔离；`redraw=false` 降级成只出译文 JSON；模型不可用绝不静默放行。 |
| 8 | DB 挂了主链路会挂吗？ | 不会。复核台是旁路，`recordReview()` catch 后只记 warning；健康探针关掉 DB 检查、Hikari `min-idle=0`；查询接口 503 显式暴露而不是空数组骗人。 |
| 9 | 为什么 `zh-TW` 不算翻译？ | 简→繁是字符集转换 + 地区用语本地化，不该调翻译模型；单列 `convertOnly` 分支走词表（生产接 OpenCC4j），QC 项改成「是否残留简体字」。 |
| 10 | 合规为什么用规则不用模型？ | 合规要 100% 可举证、零成本、零幻觉；规则清单带 `ruleId / basis / suggestion`，法务可审可改；模型 `compliance` 标记默认关闭，只作为可选信号。归一处理防绕过。 |
| 11 | 成本怎么算？有数据吗？ | 没有线上数据，不编百分比。按调用次数口径讲结构性省钱：版面 1 次/图且 5 语种共享缓存、GATE 短路后 0 下游调用、翻译走便宜纯文本、重绘 0 模型调用、繁中 0 调用。**短路率就是成本模型**。 |
| 12 | 怎么评估效果？ | 目前只有 5 个场景的功能验证，**还没有评测集和线上指标**，这是我明确列为上线前置的项。要补：抽检集的中文检出率/误擦率、bbox IoU、译文溢出率、QC 与人工盲评一致率、短路率、单图模型成本、复核台积压与 SLA 达成率。 |
| 13 | 生产还差什么？ | 主任务状态与 `dedupKey` 仍是内存 Map（`iloc_task`/`iloc_dedup` 表已建未接）；复核台写接口与前端、承接团队/SLA 未定；法务词表未定稿；OSS/S3/CDN 未接；真模型 POC 评测集；灰度与回滚口径待商品系统对齐。 |
| 14 | 为什么选 MyBatis 不用 JPA？ | 复核台是明确的 SQL 场景：需要 `FOR UPDATE SKIP LOCKED` 领单、`version` CAS 审批、`ON DUPLICATE KEY UPDATE`、`INSERT IGNORE`、按队列+SLA 的复合索引查询。XML 里 SQL 可见可审，比 ORM 自动生成的更可控。 |
| 15 | LangChain4j 踩了什么坑？ | 1.x 的 `ChatModel` / `chatModel()` / `ChatResponse` 换包，0.3x 的 `ChatLanguageModel` 没了；这些差异被我收敛在适配类的一个私有 `call()` 里。另外 `@AiService` 工具错误处理器要显式声明，否则异常原文会发给模型厂商。 |
| 16 | 复杂背景真的不做？业务能接受？ | 这是拍板口径：不采购 inpainting、不擦不译不转人工，原图复用并留痕 `UNTOUCHED`。理由是生成式擦除会改坏商品主体、结果不可复现、额外计费；业务宁可部分站点保留中文图，也不接受毁图。 |
| 17 | 如果再给你两周做什么？ | ① 把主任务/幂等迁到已建的两张表，去掉内存 Map；② 接 OSS/S3 + 真实 CDN；③ 复核台审批接口 + 三栏对照前端 + 审计回放；④ 1000 张分层抽样评测集，量化短路率与人工介入率；⑤ 与商品系统定灰度开关、分桶和一键回滚。 |
| 18 | 这个项目你个人贡献是什么？ | 从业务口径 → 选型核验（百炼多模态路径、坐标系冲突）→ 方案整合与编码基线 → 工程落地 → 触发/验证体系 → 上线决策推动与拍板 → 合规拦截与复核台存储，全链路由我主导。重点不是写了多少代码，是**在成本、合规、可控之间做的那几次取舍**。 |

---

## 9. 边界与坦诚（面试反而加分，别藏）

**已完成**：可运行工程、双 profile、4 种触发收敛、5 场景零密钥验证、真实 URL 联调、成品落 `out/`、本机 MySQL 建库 + 6 表 DDL + 端到端真实写入、22 个测试、9 份同步文档与看板。

**未完成 / 未验证**：
1. `GET /tasks/{id}` 的任务状态与 `dedupKey` 仍是进程内 `ConcurrentHashMap`，`iloc_task` / `iloc_dedup` 已建表**但未接入**（重启丢任务）。
2. 复核台只有读接口 + 写入出口，没有审批写接口、前端、承接团队与 SLA 运营机制；MQ 消费者与定时任务也还没接线（门面已留好）。
3. 法务词表是初始清单（`compliance-v1` 里写明「范围待法务确认」），不能当生产规则用。
4. 对象存储 / CDN 未接，成品目前落本地 `out/`，`urlFor()` 返回 `file://`。
5. 真模型只做过联调验证，**没有评测集、没有准确率/成本等线上指标**。
6. 第 6 项上线决策「灰度比例与回滚口径」未拍板；`PUBLISH` 阶段目前只打日志。
7. `zh-TW` 简繁转换是示意词表，生产需接 OpenCC4j；两级缓存是 `ConcurrentHashMap`，生产需换 Caffeine/Redis + TTL。

> **讲法**：「这些我都会主动说，因为分清『工程做完』和『业务上线』是两件事。我把能自动做的做完、拿不准的全部转人工，上线前置项我列得很清楚。」

---

## 10. 简历 bullet（可直接用，不夸大）

- 主导设计并落地跨境电商商品图**中文本地化 Agent**（JDK 21 / Spring Boot 3.5.16 / LangChain4j 1.24.1 / 阿里百炼 Qwen3-VL），支持 `en/ru/ko/ja/zh-TW` 五语种出图，原图只读、新图新 key。
- 采用 **Supervisor 状态机 + LLM 节点内决策**替代端到端生成与 ReAct：版面分析与翻译解耦、语言无关结果缓存复用、Java 确定性重绘，收敛模型调用成本并保证结果可审、可复现、可回滚；`@AiService` 仅暴露只读工具，有计费/副作用动作由状态机独占。
- 解决多模态 bbox 坐标系漂移（28 对齐预处理 + 0–1000 强制归一 + 几何/自洽校验）、跨语种文本溢出（二分发号 + 语种断词策略）、版本化幂等（`sha256:lang:提示词/渲染/词表/规则版本`）与 SSRF/路径穿越/凭据外泄等工程问题。
- 设计**合规前置 GATE + MySQL 人工复核台**（MyBatis，6 表）：规则命中整图拦截并输出结构化打标，事务化留痕、`SKIP LOCKED` 领单、`version` CAS 审批、审计回放；DB 故障与主链路隔离。
- 交付 30 个源文件 / 约 3200 行、22 个自动化测试、5 个零密钥端到端场景、真实图片与本机 MySQL 写入验证，以及 9 份设计与验证文档。

---

## 11. 一页速查（面试前 5 分钟瞄一眼）

| 关键词 | 值 |
|---|---|
| 核心架构 | 状态机骨架 + LLM 节点内决策；1 次视觉 → N 次文本翻译 → N 次确定性重绘 |
| Agent 决策枚举 | `PROCEED / RETRY / NEEDS_REVIEW / SKIP`；异常一律 fail-closed |
| GATE 5 分支 | `BLOCKED` > `SKIPPED` > `UNTOUCHED` > `NEEDS_REVIEW` > 正常链路 |
| 阈值 | 版面置信度 `0.85`、QC `0.80` |
| 版本号 | `layout-v4/trans-v3/qc-v1` · `render-v3` · `glossary-v1` · `compliance-v1` |
| 幂等键 | `sha256 : lang : versions`；触发层另有 `dedupKey` |
| 并发 | 图片级 8 / 模型级 16 信号量；`ilocPool` 8–32、队列 512；`triggerPool` 4 |
| 重试 | 3 次，`200×2^(i-1)+jitter`；QC 可再 RETRY 1 次 |
| 图像契约 | 0–1000 归一 bbox、28 对齐、≤1024×1024、单图 ≤10 MB / ≤4096 px |
| 语种 | en 1.25 / ru 1.45 / ko 0.95 / ja 0.90 / zh-TW 1.00（convertOnly） |
| 合规 | `compliance-v1`，5 规则 4 启用；全角/空白/大小写归一；打标 12 字段 |
| 复核台 | `iloc_review` 6 表；MyBatis 3.0.4 starter；事务 / `SKIP LOCKED` / CAS / 审计 |
| 成果数字 | 30 源文件、~3200 行、6 测试类 22/22、5 场景、6 表、9 份文档、jar ~35 MB |
| 诚实边界 | **未上线**；主任务内存态、无前端、无 OSS、无法务定稿词表、无评测集、灰度待定 |

---

> 事实来源：工程源码（`orchestrator/`、`agent/`、`adapter/`、`render/`、`compliance/`、`review/`、`parse/`、`api/`、`config/`）、`pom.xml`、`application.yml`、`compliance-rules.json`、`db/review_schema.sql`、`mapper/ReviewMapper.xml`，以及 `docs/` 下整合方案、上线决策、复核台方案与验证案例。
