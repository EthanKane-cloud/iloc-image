# 接口验证 Case 与百炼 API-Key 配置手册

> v1.0 · 2026-11-30 · 工程根目录 `/Users/ethankane/workspace/iloc-image`
> JDK 21 / Spring Boot 3.5.16 / LangChain4j 1.24.1
>
> 本文只回答两件事：
> **①** `POST /api/v1/localization/tasks` 的请求体 / 响应体到底长什么样，以及一组能直接复制执行的验证 case；
> **②** 阿里云百炼的 API Key 从哪里拿、怎么配进本工程、怎么自检连通性。
>
> 启停服务看 `工程启动步骤.md`；四种触发方式与四场景实测看 `Agent触发与验证案例.md`；编码契约看 `图片本地化Agent_整合方案_百炼版.md`。
> **服务状态**：此前按要求已暂停后台服务，本文未代为拉起。下面的 `curl` 需你先自行启动（命令见 §0.2）。

---

## 0. 两个必须先说清的前提

### 0.1 `/tasks` 是生产入口，不是本地端到端出图入口

`POST /tasks` 的 body 是**上游原始商品 JSON，不额外包一层**。它进 `ProductPayloadParser` 后会强制：

- URL 必须 `https`；
- host 必须在 `iloc.allowed-hosts` 白名单内（默认只有 `cdn.example.com`）；
- 禁止重定向，响应必须 200 且 `Content-Type: image/*`；
- ≤ 10 MB、边长 ≤ 4096 px、可被 `ImageIO` 解码；
- 同商品内按 sha256 去重。

所以**本地零外网时，图片一定全部下载失败**。这不是接口坏了：单图失败只记 warning、整包不失败，任务照样走完状态机并返回 `DONE_WITH_WARNINGS`。这类 case 用来验证「接口结构、异步任务状态、幂等、SSRF 防护、错误分支」；要肉眼验收擦除重绘效果，请用 `POST /api/v1/localization/demo`（fixture 图与脚本化模型严格配套，不联网）。

> 即便你在 mock profile 下配了真实可达 CDN：脚本化模型的 bbox 是写死给 900×600 fixture 图的，对任意真实图重绘出来的东西没有业务意义。**真图 + 真翻译 = bailian profile + 真百炼 Key + 真 CDN**，见 §7。

### 0.2 跑 case 前先起服务

```bash
cd /Users/ethankane/workspace/iloc-image
ILOC_PORT=18080 ILOC_DEMO_OUT_DIR="$PWD/out" \
  java -Djava.awt.headless=true \
    -jar target/iloc-image-0.1.0-SNAPSHOT.jar \
    --spring.profiles.active=mock

# 另开一个终端
curl -s http://127.0.0.1:18080/actuator/health     # {"status":"UP"}
```

下文所有基址统一用 `http://127.0.0.1:18080`，路径前缀统一用 `/api/v1/localization`。端口改了就把 18080 换掉。

---

## 1. 接口契约：`POST /api/v1/localization/tasks`

| 项 | 值 |
|---|---|
| Method / Path | `POST /api/v1/localization/tasks` |
| `Content-Type` | **必须** `application/json`（`consumes` 写死，否则 415） |
| Body | 原始商品 JSON 文本（`@RequestBody String`，不是包了一层 DTO 的对象） |
| 语种 / 开关 | 全在 **query**，不进 body（保证 MQ body、HTTP body、定时任务是同一份 payload） |
| 返回 | `202 Accepted` + `taskId`；任务在独立 `triggerPool` 里异步跑 |
| 幂等 | `dedupKey` 命中直接返回首次 `taskId`，不重复执行、不重复计费 |

### 1.1 Query 参数

| 参数 | 必填 | 默认 | 说明 |
|---|---|---|---|
| `langs` | 否 | `en,ru,ko,ja,zh-TW` | 逗号分隔；合法值只有这 5 个（大小写不敏感）。空串会退化成 `en` |
| `redraw` | 否 | `true` | `false` = 全局降级，只产译文 JSON、不出新图（`DEGRADED`）。**仅在图片成功解析后才看得到效果** |
| `dedupKey` | 否 | 自动算 | 不传则按 `SHA-256(productJson + "|" + langs + "|" + redraw)` 取前 24 位 hex |
| `source` | 否 | `http` | 只写进 `TaskView.source` 做来源标记；MQ 传 `mq`、定时传 `scheduler` |

### 1.2 请求体数据结构

```json
{
  "productId": "SKU-10086",
  "attributes": {
    "title": "Acme 无线耳机",
    "brand": "Acme",
    "site": "global"
  },
  "images": [
    {
      "imageId": "main_01",
      "url": "https://cdn.example.com/p/SKU-10086/main.png",
      "role": "MAIN"
    }
  ]
}
```

字段说明（`ProductPayloadParser.parse()` 的真实行为）：

| 字段 | 类型 | 必填 | 真实行为 |
|---|---|---|---|
| `productId` | string | **是** | 缺失/空白 → 整包解析失败 → 异步任务 `FAILED`，`warnings` = `ingest failed: productId missing` |
| `attributes` | object<string,string> | 否 | 用 `properties()` 遍历，值非字符串会被 `asText()` 转字符串；当前只做归一留存，不参与模型判定 |
| `images` | array | 否 | **对象元素**：读 `url` / `imageId`（缺省 `im_{下标}`）/ `role`（缺省 `DETAIL`）；**字符串元素**也支持，直接当 URL，id 为 `im_{下标}` |
| `imageUrls` | array<string> | 否 | 字符串数组，元素 id 为 `im_{当前已收集数量}`、`role=DETAIL` |

**三种图片引用形态**（等价，选一种用，别混）：

```json
{
  "productId": "SKU-10086",
  "images": [
    { "imageId": "main_01", "url": "https://cdn.example.com/a.png", "role": "MAIN" },
    { "imageId": "detail_02", "url": "https://cdn.example.com/b.png", "role": "DETAIL" }
  ]
}
```

```json
{
  "productId": "SKU-10086",
  "images": [
    "https://cdn.example.com/a.png",
    "https://cdn.example.com/b.png"
  ]
}
```

```json
{
  "productId": "SKU-10086",
  "imageUrls": [
    "https://cdn.example.com/a.png",
    "https://cdn.example.com/b.png"
  ]
}
```

> 两个已知实现细节，写 case 时避开：
> ① `images` 与 `imageUrls` 同时出现会**先收集 images 再追加 imageUrls**，且两路都用 `im_N` 生成默认 id，混用可能撞 id，建议二选一。
> ② 源码注释里提到「富文本 html 里的 img」，当前 `extractRefs()` 只实现了 `images` / `imageUrls` 两路，**html 提取未落地**。
> ③ 一个都没有图片引用时，解析器不报错、也不加 warning，任务会 `DONE` 但 `images=[]` —— 上游最好自己校验 `productId + 至少 1 张图`。

### 1.3 提交响应（HTTP 202）

```json
{
  "taskId": "T3f9a2b1c0",
  "status": "QUEUED",
  "statusUrl": "/api/v1/localization/tasks/T3f9a2b1c0"
}
```

`Map.of(...)` 无序，**字段名固定、字段顺序不保证**。`taskId` 形如 `T` + UUID 前 10 位。

### 1.4 查询结果：`GET /api/v1/localization/tasks/{taskId}`

运行中（注意 `finishedAt` / `result` 是 null，被 `spring.jackson.default-property-inclusion: non_null` **直接省略**，不是空值）：

```json
{
  "taskId": "T3f9a2b1c0",
  "dedupKey": "case-001",
  "source": "http",
  "status": "RUNNING",
  "submittedAt": 1764510000000
}
```

完成后（`TaskView` 完整结构）：

```json
{
  "taskId": "T3f9a2b1c0",
  "dedupKey": "case-001",
  "source": "http",
  "status": "DONE_WITH_WARNINGS",
  "submittedAt": 1764510000000,
  "finishedAt": 1764510000002,
  "result": {
    "taskId": "T3f9a2b1c0",
    "productId": "SKU-10086",
    "status": "DONE_WITH_WARNINGS",
    "images": [],
    "warnings": [
      "image skipped: https://not-allowed.example.org/a.png -> host not allowed: not-allowed.example.org"
    ],
    "cost": {
      "images": 0,
      "langs": 2,
      "ingestMode": "url",
      "version": "layout-v4/trans-v3/qc-v1:render-v3",
      "complianceVersion": "compliance-v1",
      "complianceHits": 0,
      "note": "实际 token/费用按模型侧埋点补充；短路率越高成本越低"
    },
    "complianceHits": []
  }
}
```

| 层级 | 字段 | 类型 | 说明 |
|---|---|---|---|
| `TaskView` | `taskId` / `dedupKey` / `source` / `status` | string | `status` 取值：`QUEUED`、`RUNNING`，完成后等于 `result.status` |
| | `submittedAt` / `finishedAt` | long / long\|null | epoch 毫秒；`finishedAt` 运行中为 null（字段被省略） |
| | `result` | object\|null | `PipelineResult`；运行中省略 |
| `PipelineResult` | `taskId` / `productId` | string | 解析失败时 `productId` = `"?"` |
| | `status` | enum | `DONE` / `DONE_WITH_WARNINGS` / `FAILED` / `NEEDS_REVIEW` / `DEGRADED` |
| | `images` | array | `RenderedImage`，语种级 fan-out 展开；无图时 `[]` |
| | `warnings` | array\<string\> | 单图失败隔离、模型异常、QC 不过都往这里记 |
| | `cost` | object | 固定 7 个 key：`images`、`langs`、`ingestMode`（`/tasks` 恒为 `url`，`/demo` 为 `parsed`）、`version`、`note`、`complianceVersion`、`complianceHits`（数量） |
| | `complianceHits` | array | 2026-12-01 新增，本次任务全部非法文字打标；无命中为 `[]`。字段见下表 |
| `RenderedImage` | `imageId` / `lang` / `objectKey` / `url` / `status` | string | `status`：`SKIPPED` / `UNTOUCHED` / `BLOCKED` / `REDRAWN` / `NEEDS_REVIEW` / `DEGRADED` / `FAILED` |
| | `qc` | object | `score`(double)、`residualChinese` / `overflow` / `occlusion`(bool)、`issues`(array\<string\>) |
| `ComplianceHit` | `imageId` / `boxId` / `text` | string | 命中框与中文原文，运营据此判断 |
| | `ruleId` / `category` / `matchedTerm` | string | 哪条规则、什么类别、实际命中的词（正则命中为 `REGEX:...`） |
| | `action` / `reason` / `suggestion` / `basis` | string | `BLOCK`（法务队列）/`REVIEW`（运营队列）、拦截原因、处置建议、规则依据 |
| | `source` / `rulesVersion` | string | `RULE`（本地清单）/`MODEL`（模型标记，默认关闭）；规则版本 |

> **2026-12-01 新增两个状态**：`UNTOUCHED` = 中文压在商品主体/Logo/复杂花纹上，按拍板**不处理**，
> `url` 原样是原图、不写 warning、不进复核队列；`BLOCKED` = 命中非法文字清单，禁止翻译/重绘，
> `url` 也是原图，同时 `complianceHits` 给出打标明细。
> 运营查打标：`GET /api/v1/localization/review/hits`；查全部留痕：`/review/records`；
> 查规则版本与开关：`/review/config`。规则文件 `src/main/resources/compliance-rules.json`。

`RenderedImage` 出图时的样子：

```json
{
  "imageId": "main_01",
  "lang": "en",
  "objectKey": "iloc/main_01/1a2b3c4d5e6f/en_v3.png",
  "url": "file:///Users/ethankane/workspace/iloc-image/out/iloc/main_01/1a2b3c4d5e6f/en_v3.png",
  "qc": {
    "score": 0.95,
    "residualChinese": false,
    "overflow": false,
    "occlusion": false,
    "issues": []
  },
  "status": "REDRAWN"
}
```

> 两个容易误读的返回值：
> - `redraw=false` 时 `RenderedImage.url` 里放的是**译文 JSON 字符串**，不是 URL；`objectKey=""`、`status=DEGRADED`、`qc.issues=["TRANSLATE_ONLY"]`。
> - 无中文短路时 `lang="ALL"`、`objectKey=""`、`status=SKIPPED`、`qc.score=1.0`。

### 1.5 其他响应

| 场景 | 响应 |
|---|---|
| `GET /tasks/{未知 id}` | `404` + `{"error":"unknown taskId: xxx"}` |
| `GET /tasks` | `200` + `TaskView[]`，按 `submittedAt` 倒序（内存态，重启清空） |
| `POST /tasks/sync` | `200` + 裸 `PipelineResult`（同步跑，同样走 URL 白名单下载） |
| `POST /demo` 在 bailian profile | `409` + `{"error":"demo 仅在 mock profile 可用；当前是 bailian profile","hint":"..."}` |
| `Content-Type` 不是 `application/json` | `415` |
| `langs=fr` 等非法语种 | **当前未做参数校验 → 500**（`Lang.of()` 抛异常没被 catch），不是 400。已知待补项 |

---

## 2. 可直接执行的验证 case

统一约定：`BASE=http://127.0.0.1:18080/api/v1/localization`。建议 `apt/brew install jq`。

### Case 1｜最小可用（零外网、最快，推荐第一个跑）

故意用**不在白名单**的 host，`ProductPayloadParser` 会立刻抛 `SecurityException`，不发网络请求、不等 8 秒超时：

```bash
BASE=http://127.0.0.1:18080/api/v1/localization

TASK_ID=$(curl -sS -X POST "$BASE/tasks?dedupKey=case-001&langs=en,ru" \
  -H 'Content-Type: application/json' \
  -d '{"productId":"SKU-10086","imageUrls":["https://not-allowed.example.org/a.png"]}' \
  | jq -r .taskId)

echo "taskId=$TASK_ID"
curl -sS "$BASE/tasks/$TASK_ID" | jq .
```

**预期**：提交立刻返回 202 / `QUEUED`；查询（异步，等 0.2~1 秒）为
`status=DONE_WITH_WARNINGS`、`result.images=[]`、`result.cost.ingestMode="url"`、
`result.cost.langs=2`、`result.warnings[0]` 含 `host not allowed: not-allowed.example.org`。

轮询直到终态：

```bash
for i in $(seq 1 30); do
  R=$(curl -sS "$BASE/tasks/$TASK_ID")
  ST=$(echo "$R" | jq -r .status)
  echo "$i  $ST"
  case "$ST" in DONE|DONE_WITH_WARNINGS|FAILED|NEEDS_REVIEW|DEGRADED) break;; esac
  sleep 0.2
done
echo "$R" | jq .
```

### Case 2｜完整字段 + 对象数组形态

```bash
curl -sS -X POST "$BASE/tasks?dedupKey=case-002&langs=en,ru,ko,ja,zh-TW&source=http" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<'JSON'
{
  "productId": "SKU-10086",
  "attributes": {
    "title": "Acme 无线耳机",
    "brand": "Acme",
    "site": "global"
  },
  "images": [
    { "imageId": "main_01", "url": "https://not-allowed.example.org/main.png", "role": "MAIN" },
    { "imageId": "detail_02", "url": "https://not-allowed.example.org/detail.png", "role": "DETAIL" }
  ]
}
JSON
```

**预期**：`result.cost.langs=5`、`result.warnings` 2 条（两张图各自被白名单拦下）、`result.productId="SKU-10086"`。
把 `images` 换成纯字符串数组、或改用 `imageUrls`，结果结构一致（见 §1.2 三形态）。

### Case 3｜幂等（生产最该验的一条）

```bash
# 第一次
curl -sS -X POST "$BASE/tasks?dedupKey=SKU-10086-v1&langs=en" \
  -H 'Content-Type: application/json' \
  -d '{"productId":"SKU-10086","imageUrls":["https://not-allowed.example.org/a.png"]}'

# 第二次：故意改 body、改语种，dedupKey 不变
curl -sS -X POST "$BASE/tasks?dedupKey=SKU-10086-v1&langs=ja" \
  -H 'Content-Type: application/json' \
  -d '{"productId":"SKU-99999","imageUrls":["https://not-allowed.example.org/b.png"]}'
```

**预期**：两次返回**同一个 `taskId`**（`dedupKey` 显式指定时按它去重，不按 body），日志打
`dedup hit key=SKU-10086-v1 -> taskId=... (skip re-run)`；`GET /tasks/{id}` 里仍是第一次的 `productId`。
不传 `dedupKey` 时才按 body 指纹去重 —— 改一个字节就会生成新任务。

### Case 4｜缺 `productId` → 异步任务内部 FAILED

```bash
TASK_ID=$(curl -sS -X POST "$BASE/tasks?dedupKey=case-004" \
  -H 'Content-Type: application/json' \
  -d '{"imageUrls":["https://not-allowed.example.org/a.png"]}' | jq -r .taskId)
curl -sS "$BASE/tasks/$TASK_ID" \
  | jq '.status, (.result.productId // "pending"), (.result.warnings // [])'
```

**预期**：接口本身仍是 `202`（异步），但任务 `status=FAILED`、`result.productId="?"`、
`result.warnings=["ingest failed: productId missing"]`、空 `images`、空 `cost`。
非法 JSON（如 `{not json`）走同一分支，warning 是 `ingest failed: <Jackson 解析异常>`。

### Case 5｜语种 / 降级开关 / 错误参数

```bash
# 5.1 只出单语种
curl -sS -X POST "$BASE/tasks?dedupKey=case-005&langs=zh-TW&redraw=false" \
  -H 'Content-Type: application/json' \
  -d '{"productId":"SKU-10086","imageUrls":["https://not-allowed.example.org/a.png"]}' | jq .

# 5.2 非 https（白名单短路，warning 里 host 仍显示域名，别被误导）
curl -sS -X POST "$BASE/tasks?dedupKey=case-006" \
  -H 'Content-Type: application/json' \
  -d '{"productId":"SKU-10086","images":["http://cdn.example.com/a.png"]}' | jq .

# 5.3 缺 Content-Type → 415
curl -sS -o /dev/null -w '%{http_code}\n' -X POST "$BASE/tasks" \
  -d '{"productId":"SKU-10086"}'

# 5.4 未知 taskId → 404
curl -sS -i "$BASE/tasks/T-not-exist"

# 5.5 非法语种 → 当前是 500（不是 400，已知待补）
curl -sS -o /dev/null -w '%{http_code}\n' -X POST "$BASE/tasks?langs=fr" \
  -H 'Content-Type: application/json' -d '{"productId":"SKU-10086"}'
```

`langs` / `redraw` 在图片全被拒时只体现在 `cost.langs` 上；要看 `DEGRADED` 与译文 JSON，用 `POST /demo?case=ok&redraw=false`（`result.images[*].status=DEGRADED`、`url` 是译文 JSON）。

### Case 6｜对照：端到端出图（零密钥）

```bash
curl -sS -X POST "$BASE/demo?case=ok" | jq '.scenario, .result.status, .modelCalls, .outputFiles'
```

**预期**：`DONE`、5×`REDRAWN`、模型调用 `visionCalls=1 / textCalls=4 / qcCalls=5 / decisionCalls=0`、5 张 PNG 落在 `out/case-ok-*/`。
`/demo` 走 `runParsed(...)` 离线入口（`ingestMode="parsed"`），绕过 URL 下载，其余状态机与 `/tasks` 完全同一份代码 —— 这是「本地验链路」和「生产验数据」的分工，不是两套实现。

**两个新口径的对照场景**（2026-12-01）：

```bash
curl -sS -X POST "$BASE/demo?case=complex" | jq '.result.status, [.result.images[].status]'
# → DONE + ["UNTOUCHED"]：中文压在复杂背景上，不处理、原图复用

curl -sS -X POST "$BASE/demo?case=illegal" | jq '.result.status, .result.complianceHits'
# → DONE_WITH_WARNINGS + 打标数组（ruleId / matchedTerm / suggestion / basis 等）
```

打标也可用 `GET "$BASE/review/hits"` 跨任务查询；规则清单在 `compliance-rules.json`。

### Case 清单速查

| # | 验什么 | 关键预期 |
|---|---|---|
| 1 | 接口结构 / 异步状态机 / SSRF 拒绝 | 202 → `DONE_WITH_WARNINGS`、`images=[]`、`warnings` 含 `host not allowed` |
| 2 | 完整字段 / 对象数组形态 / 5 语种 | `cost.langs=5`、2 条 warning、`productId` 正确透传 |
| 3 | 幂等 | 同 `dedupKey` 两次同 `taskId`，不二次执行 |
| 4 | 整包解析失败 | 202 但任务 `FAILED`、`productId="?"` |
| 5 | 参数与错误分支 | 415 / 404 / 非法语种 500 / `redraw=false` 需真图才生效 |
| 6 | 端到端出图 | 用 `/demo`，`DONE` + 5 张 PNG |

---

## 3. 让 `/tasks` / `/tasks/sync` 真跑通：图片域名白名单

两个接口共用同一个 `ProductPayloadParser`。body 里的图片 URL 必须满足 §0.1 全部约束，其中 host 必须在 `iloc.allowed-hosts` 白名单内（默认只有 `cdn.example.com`）。不在白名单就会看到：

```
image skipped: https://img.shetu66.com/2023/12/30/170389247939890861.png -> host not allowed: img.shetu66.com
```

这是 **warning，不是异常**：单图失败隔离，任务照常走完。`POST /tasks` 异步查得 `DONE_WITH_WARNINGS` + `images=[]`；`POST /tasks/sync` 直接返回一个 `images=[]` 的 `PipelineResult`。

### 3.1 放行域名（必须重启）

`@Value` 在 `ProductPayloadParser` 构造时一次性注入，运行时改环境变量或改 yml **不生效**；没有 `@RefreshScope`，actuator 也只暴露了 `health,info`。

```bash
# ① 停掉当前实例
kill $(lsof -ti tcp:18080)

# ② 带白名单重启 —— 下面两种写法二选一，别同时给
# 写法 A：环境变量
ILOC_ALLOWED_HOSTS=img.shetu66.com \
  java -Djava.awt.headless=true \
    -jar target/iloc-image-0.1.0-SNAPSHOT.jar \
    --spring.profiles.active=mock

# 写法 B：命令行参数（优先级更高，适合临时验证）
java -Djava.awt.headless=true \
  -jar target/iloc-image-0.1.0-SNAPSHOT.jar \
  --spring.profiles.active=mock \
  --iloc.allowed-hosts=img.shetu66.com
```

IDE 里跑的话，把环境变量 / 参数加到 Run Configuration 再重启；只在当前 shell `export` 不会影响已启动的进程。

### 3.2 白名单三条硬规则

| 规则 | 说明 |
|---|---|
| **精确 host 匹配** | 只比 `uri.getHost()`，不支持 `*.shetu66.com` 通配，也不自动放行子域名。图片分散在多个域名就逐个列全 |
| **逗号分隔、不带空格** | `ILOC_ALLOWED_HOSTS=a.com,b.com` ✅；`a.com, b.com` ❌（旧 jar 里第二项带前导空格，永远匹配不上）。源码已补 `trim` + 去空项 + `Set.copyOf` 去重，**需重新构建才生效** |
| **必须重启生效** | 见 §3.1 |

> 白名单是 SSRF 防护，故意只做精确匹配：别为了省事设成通配或把公网 CDN 全放进来。

### 3.3 实测：放行后这张图能不能下载成功

对 `https://img.shetu66.com/2023/12/30/170389247939890861.png` 的实测结果（2026-11-30，curl 不跟随重定向，与 Java `followRedirects(NEVER)` 行为一致）：

| 约束 | 实测值 | 结论 |
|---|---|---|
| scheme | `https` | ✅ |
| 重定向 | `HTTP/2 200`，无 `Location` | ✅ |
| 状态码 | `200` | ✅ |
| `Content-Type` | `image/png` | ✅ |
| 体积 | `248236` B ≈ 242 KB（上限 10 MB） | ✅ |
| 尺寸 | `750 × 1000` px（上限 4096） | ✅ |
| 可解码 | PNG 8-bit RGBA，`ImageIO` 原生支持（webp 才会解不出） | ✅ |

**结论：把 `img.shetu66.com` 加进白名单并重启，下载与解码这一关不会再报错。**

### 3.4 放行后的调用与预期结果

```bash
curl -sS -X POST 'http://127.0.0.1:18080/api/v1/localization/tasks/sync?langs=en,ru' \
  -H 'Content-Type: application/json' \
  -d '{"productId":"SKU-10086","imageUrls":["https://img.shetu66.com/2023/12/30/170389247939890861.png"]}' \
  | jq '{status, productId, warnings, cost, images: [.images[] | {imageId, lang, status}]}'
```

- **mock profile**：`status=DONE`、`cost.images=1`、`cost.ingestMode="url"`、每个语种一条 `REDRAWN`；成品落在 `out/default/iloc/im_0/<sha12>/<lang>_v3.png`（`/tasks/sync` 不调 `beginCase()`，所以是 `default` 目录而非 `case-*`，别和 `/demo` 的产物混了）。
  ⚠️ **但版面是 `ScriptedChatModel` 写死的**（`b1=[60,70,430,150]`、`b2=[60,190,430,250]`，对应 fixture 900×600 图上的「限时直降 / 包邮」），跟这张 750×1000 真实图的文字位置毫无关系。链路能跑通、能出 5 张图，但擦除位置和译文内容没有业务意义 —— **验真图必须切 bailian**。
- **bailian profile**：真调 `qwen3-vl-plus` 分析这张图，结果取决于模型给的中文框与 `erasureSafe` / `bgType` 判定；复杂背景会得到 `UNTOUCHED`（不处理、原图复用），命中非法文字清单则 `BLOCKED` + 打标 —— 都是 2026-12-01 拍板后的设计行为，不是 bug。先按 §5 配好 `ILOC_BAILIAN_API_KEY`，并用 `langs=en` 单语种小流量试。
- 素材来自第三方站点，注意版权，仅用于本地联调。

### 3.5 成品落盘与 `url` 为什么不再是模拟 CDN 地址

之前 `Orchestrator` 把成品 URL 硬编码成 `https://cdn.example.com/` + objectKey，`InMemoryImageStore` 又只把 PNG 放内存 —— 地址是假的，磁盘上也没有文件。现在两处都改了：

| 变化 | 现在的行为 |
|---|---|
| 成品文件 | `ImageStore.publish()` 同步写到 `iloc.publish.out-dir`（默认 `out`）+ objectKey |
| 原图留档 | `putSource()` 额外写 `out/source/<imageId>.png`，便于和成品对比 |
| 响应 `url` | 由 `ImageStore.urlFor(objectKey)` 决定：本地实现返回 `file://` 绝对路径，OSS/S3 实现返回真实 CDN URL |
| 目录结构 | `out/iloc/<imageId>/<sha12>/<lang>_v3.png`（非 mock）；mock 的 `/demo` 仍是 `out/case-*/iloc/...` |
| 开关 | `ILOC_PUBLISH_LOCAL_ENABLED=false` → 不落盘、URL 回退占位 CDN；生产应整体替换成 OSS/S3 版 `ImageStore` |

```bash
# 换目录 / 关落盘
export ILOC_PUBLISH_OUT_DIR=/Users/ethankane/workspace/iloc-image/out
export ILOC_PUBLISH_LOCAL_ENABLED=false

# 从响应里直接取成品路径（file:// → 本地路径）
curl -sS -X POST 'http://127.0.0.1:18080/api/v1/localization/tasks/sync?langs=en' \
  -H 'Content-Type: application/json' \
  -d '{"productId":"SKU-10086","imageUrls":["https://img.shetu66.com/2023/12/30/170389247939890861.png"]}' \
  | jq -r '.images[].url' | sed 's#^file://##'
```

`objectKey` 含上游可控的 `imageId`，两个落盘实现都加了 `safeResolve` 做 `../` 路径穿越校验，
越界直接抛异常转 `DEGRADED` / warning，不会把文件写到 `out/` 外面。
回归测试 `src/test/java/com/acme/iloc/config/ImageStorePublishTest.java`（4 条：落盘 + file URL、路径穿越、开关、原图留档）。

---

## 4. 百炼 API Key：怎么拿

### 4.1 五步

1. **登录 / 开通**：用阿里云账号登录 [百炼控制台](https://bailian.console.aliyun.com/)（未开通按控制台提示完成开通与实名认证；是否有免费额度、模型是否需单独开通，以控制台当前展示为准）。
2. **先选地域**：控制台右上角切换地域（如「华北2（北京）」）。**各地域的 API Key、接入域名、模型列表互相独立，不能跨地域混用**。
3. **进 API Key 页**：例如北京地域 `https://bailian.console.aliyun.com/cn-beijing/model/settings/api-key`（控制台左侧「API Key」/ 旧版叫「密钥管理」）→ 点 **创建 API Key**。弹窗三项：
   - **归属账号**：默认阿里云主账号；团队成员/应用隔离可选 RAM 用户。
   - **归属业务空间**：默认「默认业务空间」（可调用全部标准模型）；需要权限隔离/独立成本核算才选子空间。
   - **权限**：测试选「全部」；生产可选「自定义」，配 IP 白名单 + 可访问模型范围。
4. **立刻复制保存**：新版 Key **只在创建成功的弹窗里完整显示一次**，关闭后列表只剩脱敏值，无法再次查看；没存下来只能重置或重新创建。
5. **确认 Key 类型**：本工程是后端服务，必须用**按量付费**的 API Key（`sk-` 前缀）。**Token Plan / Coding Plan 的专属 Key 只允许 Claude Code、Codex 等交互式工具使用，不能用于后端服务**，拿错了会 401/403。

> 创建失败（按钮灰）→ 需要超级管理员或业务空间管理员角色。
> 需要程序化创建/轮换 → 用 ModelStudio OpenAPI（`CreateApiKey` / `ListApiKeys`），走主账号或 RAM 用户的 AccessKey，与控制台角色权限相互独立。

### 4.2 配套的 Base URL（官方，2026-10 更新）

工程默认值就是第一行，**必须与 Key 的地域/计费方案配套，否则 401**：

| 地域 | OpenAI 兼容 Base URL |
|---|---|
| 华北2（北京）· 默认 | `https://dashscope.aliyuncs.com/compatible-mode/v1` |
| 新加坡 | `https://dashscope-intl.aliyuncs.com/compatible-mode/v1` |
| 美国（弗吉尼亚） | `https://dashscope-us.aliyuncs.com/compatible-mode/v1` |
| 中国香港 | `https://cn-hongkong.dashscope.aliyuncs.com/compatible-mode/v1` |
| 业务空间专属域名（生产推荐） | `https://{WorkspaceId}.cn-beijing.maas.aliyuncs.com/compatible-mode/v1` |

> 工程走的是 **OpenAI 兼容 `chat/completions`**，不是 DashScope 原生 `/api/v1`，也不要填 Anthropic 兼容地址。

---

## 5. 把 Key 配进 `iloc-image`

### 5.1 名字别搞混

| 名字 | 谁用 |
|---|---|
| `DASHSCOPE_API_KEY` | 百炼官方示例、curl / OpenAI SDK 的标准环境变量 |
| **`ILOC_BAILIAN_API_KEY`** | **本工程读的是这个**（`application-bailian.yml` 里写死 `${ILOC_BAILIAN_API_KEY}`） |

只设 `DASHSCOPE_API_KEY` 就启动 bailian profile，会直接报占位符无法解析。

### 5.2 配置链路

```
ILOC_BAILIAN_API_KEY  →  application-bailian.yml : iloc.bailian.api-key
                      →  BailianConfig.visionModel() / textModel()
                      →  OpenAiChatModel（qwen3-vl-plus / qwen-plus，responseFormat=json_object）
                      →  LangChain4jMultimodalClient / LocalizationAgent
```

### 5.3 启动命令

```bash
cd /Users/ethankane/workspace/iloc-image

export DASHSCOPE_API_KEY='sk-你的真实Key'                 # 官方标准名，给 §6 自检用
export ILOC_BAILIAN_API_KEY="$DASHSCOPE_API_KEY"           # 本工程读这个
export ILOC_BAILIAN_BASE_URL='https://dashscope.aliyuncs.com/compatible-mode/v1'
export ILOC_BAILIAN_VISION_MODEL=qwen3-vl-plus
export ILOC_BAILIAN_TEXT_MODEL=qwen-plus
export ILOC_ALLOWED_HOSTS=cdn.your-domain.com              # 真实图片 CDN 域名

java -Djava.awt.headless=true \
  -jar target/iloc-image-0.1.0-SNAPSHOT.jar \
  --spring.profiles.active=bailian
```

也可不设环境变量、直接传命令行参数（优先级更高）：
`--iloc.bailian.api-key=sk-xxx --iloc.bailian.base-url=...`，但**命令行会进进程列表/历史，不推荐**。

| 配置键 | 环境变量 | 默认值 |
|---|---|---|
| `iloc.bailian.api-key` | `ILOC_BAILIAN_API_KEY` | **无，必填** |
| `iloc.bailian.base-url` | `ILOC_BAILIAN_BASE_URL` | `https://dashscope.aliyuncs.com/compatible-mode/v1` |
| `iloc.bailian.vision-model` | `ILOC_BAILIAN_VISION_MODEL` | `qwen3-vl-plus` |
| `iloc.bailian.text-model` | `ILOC_BAILIAN_TEXT_MODEL` | `qwen-plus` |
| `iloc.allowed-hosts` | `ILOC_ALLOWED_HOSTS` | `cdn.example.com`（当前工程已改为 `img.shetu66.com`） |
| `iloc.publish.out-dir` | `ILOC_PUBLISH_OUT_DIR` | `out` |
| `iloc.publish.local-enabled` | `ILOC_PUBLISH_LOCAL_ENABLED` | `true` |
| `iloc.compliance.enabled` | `ILOC_COMPLIANCE_ENABLED` | `true` |
| `iloc.compliance.use-model-flag` | `ILOC_COMPLIANCE_USE_MODEL_FLAG` | `false` |
| `iloc.compliance.rules-location` | `ILOC_COMPLIANCE_RULES` | `classpath:compliance-rules.json` |
| `iloc.review.store` | `ILOC_REVIEW_STORE` | **`db`**（2026-12-01 起默认；`memory` 仅本地排障） |
| `spring.datasource.url` | `ILOC_DB_URL` | 由下列 5 项拼出，完整 URL 优先 |
| `spring.datasource.username` / `password` | `ILOC_DB_USER` / `ILOC_DB_PASSWORD` | `admin` / **空** |
| 数据源 host / port / 库名 | `ILOC_DB_HOST` / `ILOC_DB_PORT` / `ILOC_DB_NAME` | `127.0.0.1` / `3306` / `iloc_review` |
| `management.health.db.enabled` | `ILOC_DB_HEALTH_ENABLED` | `false`（DB 挂了不影响 `/actuator/health`） |
| `spring.profiles.active` | `ILOC_PROFILE` | `mock`（当前工程已改为 `bailian`） |

> 新增 `GET /api/v1/localization/review/{config,hits,records}` 三个只读端点：
> 分别看「规则版本/条数/开关 + 存储类型 + `dbTarget`」「非法文字打标」「复核留痕」。
> **默认读 MySQL**：本机 `iloc_review` 库与 6 张表已于 2026-12-01 建好（`admin` 空密码），
> 未执行 `db/review_schema.sql` 或连不上库时，`/review/hits` 与 `/review/records`
> 返回 **503 `review DB unavailable`**，而不是空数组；主链路出图不受影响。
> 完整连接清单、DDL 执行与自检见 `人工复核台设计方案_MyBatis.md` §6。

### 5.4 切到 bailian 后行为变化

- `MockConfig` 不再生效 → `ScriptedChatModel` / `LocalDiskImageStore` 不加载 → **`POST /demo` 返回 409**。
- `ImageStore` 换成 `InMemoryImageStore` + 本地落盘：成品写 `out/iloc/...`、原图写 `out/source/`，`RenderedImage.url` 返回 `file://` 绝对路径（不再是模拟 CDN 地址）。生产换 OSS/S3 实现或设 `ILOC_PUBLISH_LOCAL_ENABLED=false`，详见 §3.5。
- `/tasks`、`/tasks/sync` 走真实 URL 下载 + SSRF 白名单；真图、真翻译、真计费。
- 先用 `langs=en` + 单图小流量验证，别一上来灌 5 语种全量。

---

## 6. Key 连通性自检（不用起工程）

### 6.1 纯文本模型

```bash
curl -sS "$ILOC_BAILIAN_BASE_URL/chat/completions" \
  -H "Authorization: Bearer $DASHSCOPE_API_KEY" \
  -H 'Content-Type: application/json' \
  -d '{"model":"qwen-plus","messages":[{"role":"user","content":"只回复一个 JSON：{\"ok\":true}"}]}' \
  | jq '.choices[0].message.content, .usage'
```

### 6.2 视觉模型（工程真正依赖的路径）

```bash
curl -sS "$ILOC_BAILIAN_BASE_URL/chat/completions" \
  -H "Authorization: Bearer $DASHSCOPE_API_KEY" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<'JSON'
{
  "model": "qwen3-vl-plus",
  "messages": [{
    "role": "user",
    "content": [
      { "type": "text", "text": "Return JSON only: does this image contain Chinese text? {\"containsChinese\": bool, \"boxes\": []}" },
      { "type": "image_url", "image_url": { "url": "https://你的公网可达图片地址/a.png" } }
    ]
  }]
}
JSON
```

图片 URL 必须公网可达（也可用 base64 data URL）。工程用的是 `json_object`：提示词里必须含「JSON」字样，且 **图像输入下不要用 `json_schema`**。若报模型不存在，到控制台模型列表取当前可用的 VL 模型名，用 `ILOC_BAILIAN_VISION_MODEL` 覆盖。

自检通过后再起工程，用 §2 Case 1 的结构把 URL 换成真实 CDN 图片，观察 `result.images[*].status` 是否为 `REDRAWN`。

---

## 7. 密钥安全与排障

### 7.1 安全红线

- 不写进 `application*.yml`、不提交 git、不进前端/客户端；用环境变量、K8s Secret 或密钥管理服务。
- 按应用拆 Key（便于追踪与单独撤销）、生产配 IP 白名单、定期轮转。
- 临时场景可用**临时 API Key**（最长 1800 秒）；长期 Key 无失效时间，删了立即失效且不可恢复。
- 后台服务用 systemd 时：`EnvironmentFile=/etc/your-app/env` + `chmod 600`，别用 `sudo java ...`（`sudo` 默认不继承环境变量，需要 `sudo -E`）。
- 日志与报错里不要打印完整 Key；本工程 `AgentConfig` 已显式配置工具错误处理，避免异常原文外发给模型厂商。

### 7.2 排障表

| 现象 | 原因 | 处理 |
|---|---|---|
| 启动报 `Could not resolve placeholder 'ILOC_BAILIAN_API_KEY'` | 只设了 `DASHSCOPE_API_KEY` 或没设 | `export ILOC_BAILIAN_API_KEY=...`；确认 profile 是 bailian |
| 百炼 401 / 403 | Key 与地域 / 计费方案不配套、复制不完整、用了 Token/Coding Plan Key、IP 白名单拦截 | 核对 §4.2 表格；`ILOC_BAILIAN_BASE_URL` 与 Key 同地域；重建 Key |
| Key 明文找不到了 | 新版只在创建时显示一次 | 重置或重新创建，并更新所有引用处 |
| 模型名报错 / 无 VL 能力 | 各地域模型列表不同、模型升级 | 控制台查当前可用 VL 模型，覆盖 `ILOC_BAILIAN_VISION_MODEL` |
| 环境变量设了但读不到 | 临时变量只在当前 shell；IDE / 已启动的服务不会热加载 | 重开终端、重启 IDE/服务；systemd 用 `EnvironmentFile`；`sudo -E` |
| 调用返回额度/欠费错误 | 免费额度用尽、未开通按量付费 | 控制台查账单与模型开通状态 |
| 非法 JSON / 中文框坐标乱飞 | 不是 Key 问题 | 见 `阿里百炼对接确认与落地方案.md`；工程侧有 `BailianLayoutValidator` 做归一与几何校验，不合格转 `NEEDS_REVIEW` |
| `/demo` 409 | 当前是 bailian profile | demo 只在 mock 下可用 |

---

## 8. 这份 case 验了什么、没验什么

**验了**：`/tasks` 的请求/响应数据结构、异步状态机 `QUEUED → RUNNING → 终态`、幂等键、单图失败隔离、整包解析失败、SSRF 白名单、参数与错误分支；百炼 Key 的获取路径、地域配套、注入链路与连通性自检命令。

**没验**：真实商品图的中文召回率、bbox 坐标系漂移、`json_object` 非法 JSON 率、`erasureSafe` / `bgType` / `compliance` 与人工标注的一致率、真实 RPM/TPM 与费用；以及 2026-12-01 新增的非法文字清单误报/漏报率、`UNTOUCHED` 判定与人工标注的一致率。这些必须另做 POC（见 `图片本地化Agent_整合方案_百炼版.md` §11）。新口径的两条分支已由 `GatePolicyTest` 单测覆盖，但本轮**未起服务实跑五个场景**。

**上线前仍缺**：MQ 消费者、主任务/幂等表（替掉内存 `tasks` / `dedup`；复核留痕**已默认切 MyBatis + MySQL，本机 DDL 已执行、写入已验证**）、OSS/S3 版 `ImageStore`、多语言图片回写与回调、复核台写接口与前端承接团队/SLA、指标告警、非法文字清单范围由法务确认、非法语种的参数校验（现在的 500 应改成 400）。
**复核台 DB 侧只差**：执行 `db/review_schema.sql` + 注入 `ILOC_DB_*`（见 `人工复核台设计方案_MyBatis.md` §6）。

---

## 9. 相关文档

| 文档 | 看什么 |
|---|---|
| `工程启动步骤.md` | 三种启动方式、profile 配置键、自检、停服、故障排查 |
| `Agent触发与验证案例.md` | 四种触发方式、五个场景与验收清单 |
| `人工复核台设计方案_MyBatis.md` | **默认 DB + MyBatis** 复核台设计与落地：`ILOC_DB_*` 连接清单、DDL 执行、自检、状态映射、SQL、SLA |
| `上线决策项说明与建议方案.md` | 6 个决策项逐条解释 + §0.1 拍板结果速查 |
| `图片本地化Agent_整合方案_百炼版.md` | **唯一编码基线**：契约、状态机、降级、pom 版本明细、POC 门槛 |
| `阿里百炼对接确认与落地方案.md` | 百炼 × LangChain4j 查证结论、坐标系与 JSON 坑 |
| `国际商品图片中文本地化Agent_概要设计.md` | 架构说明 |
| `国际商品图片本地化_看板.html` | 可视化总览 |

> 百炼控制台与 Base URL 官方文档（2026-11-30 核对）：
> [获取与配置 API Key](https://help.aliyun.com/document_detail/2712195.html) ·
> [Base URL 总览](https://help.aliyun.com/zh/model-studio/base-url) ·
> [北京地域 API Key 页](https://bailian.console.aliyun.com/cn-beijing/model/settings/api-key)
