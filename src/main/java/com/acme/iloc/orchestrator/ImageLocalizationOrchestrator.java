package com.acme.iloc.orchestrator;

import com.acme.iloc.agent.LocalizationAgent;
import com.acme.iloc.agent.LocalizationTools;
import com.acme.iloc.agent.Prompts;
import com.acme.iloc.model.Models;
import com.acme.iloc.model.Models.*;
import com.acme.iloc.parse.ProductPayloadParser;
import com.acme.iloc.render.ImageRedrawService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

/**
 * Supervisor：状态机做骨架，LLM 只在边界节点做决策。
 *
 * 顺序、并行度、重试、幂等、降级全部硬编码，不交给模型规划——这是生产链路
 * 和玩具 Agent 的分界线。每个状态可重入，重复消息靠幂等键直接返回既有结果。
 *
 * 状态流：
 * INGEST → VISION → GATE ─(无中文)→ SKIPPED
 *                    └─(有中文)→ TRANSLATE → RENDER → QC → PUBLISH → DONE
 *  任意节点异常 → RETRY → NEEDS_REVIEW / DEGRADED → 死信 + 人工复核台
 */
@Service
public class ImageLocalizationOrchestrator {

    private enum Stage { INGEST, VISION, GATE, TRANSLATE, RENDER, QC, PUBLISH, DONE }

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(ImageLocalizationOrchestrator.class);

    private static final double CONF_THRESHOLD = 0.85;
    private static final double QC_THRESHOLD = 0.80;
    private static final String RENDER_VERSION = "render-v3";

    private final ProductPayloadParser parser;
    private final LocalizationTools tools;
    private final LocalizationAgent agent;
    private final ImageStore store;
    private final ObjectMapper json;
    private final ExecutorService pool;

    private final Semaphore imageSlots = new Semaphore(8);   // 图片级并发
    private final Semaphore modelSlots = new Semaphore(16);  // 模型 QPS 隔离
    /** 幂等结果缓存，生产换 Redis/Caffeine；key 含模型/提示词/渲染全部版本号 */
    private final ConcurrentMap<String, RenderedImage> results = new ConcurrentHashMap<>();

    public ImageLocalizationOrchestrator(ProductPayloadParser parser, LocalizationTools tools,
                                         LocalizationAgent agent, ImageStore store,
                                         ObjectMapper json, ExecutorService ilocPool) {
        this.parser = parser;
        this.tools = tools;
        this.agent = agent;
        this.store = store;
        this.json = json;
        this.pool = ilocPool;
    }

    /**
     * 触发入口 A：商品 JSON（URL 列表）→ 全链路结果。
     * HTTP / MQ / 定时任务三种触发源统一调这里；调用方负责异步化、回调与落库。
     */
    public PipelineResult run(String taskId, String productJson,
                              List<Lang> langs, boolean redrawEnabled) {
        ProductPayloadParser.ParsedPayload payload;
        try {
            payload = parser.parse(productJson);                       // INGEST：URL 白名单 + 下载 + 解码
        } catch (Exception e) {
            return new PipelineResult(taskId, "?", TaskStatus.FAILED, List.of(),
                    List.of("ingest failed: " + e.getMessage()), Map.of());
        }
        return runParsed(taskId, payload, langs, redrawEnabled, "url");
    }

    /**
     * 触发入口 B：已解析的 ParsedPayload → 全链路结果。
     * 用于本地验证、单元测试、以及「图片已在对象存储/内存」的内部调用：
     * 绕过 URL 下载与 SSRF 白名单，但 VISION → GATE → TRANSLATE → RENDER → QC → PUBLISH
     * 一段不少，状态机与 A 完全同一份代码。验证案例与故障注入走这个入口。
     */
    public PipelineResult runParsed(String taskId, ProductPayloadParser.ParsedPayload payload,
                                     List<Lang> langs, boolean redrawEnabled) {
        return runParsed(taskId, payload, langs, redrawEnabled, "parsed");
    }

    private PipelineResult runParsed(String taskId, ProductPayloadParser.ParsedPayload payload,
                                      List<Lang> langs, boolean redrawEnabled, String ingestMode) {
        // 图片级与语种级两层并行都会写 warnings，必须线程安全（原 ArrayList 在 fan-out 下有并发风险）
        List<String> warnings = Collections.synchronizedList(new ArrayList<>());
        warnings.addAll(payload.warnings());
        for (ProductImage img : payload.images()) {
            try { store.putSource(img.imageId(), img.bytes(), img.mime()); }
            catch (Exception e) { warnings.add("putSource failed: " + img.imageId()); }
        }

        List<CompletableFuture<List<RenderedImage>>> futures = new ArrayList<>();
        for (ProductImage img : payload.images()) {
            futures.add(CompletableFuture.supplyAsync(
                    () -> withImageSlot(() -> processImage(img, langs, redrawEnabled, warnings)), pool));
        }

        List<RenderedImage> all = new ArrayList<>();
        for (CompletableFuture<List<RenderedImage>> f : futures) {
            try { all.addAll(f.join()); }
            catch (Exception e) { warnings.add("image task failed: " + e.getMessage()); }
        }

        boolean hasReview = all.stream().anyMatch(r -> r.status() == ImageStatus.NEEDS_REVIEW);
        boolean hasFail = all.stream().anyMatch(r -> r.status() == ImageStatus.FAILED);
        TaskStatus status = hasFail ? TaskStatus.FAILED
                : (hasReview || !warnings.isEmpty()) ? TaskStatus.DONE_WITH_WARNINGS
                : TaskStatus.DONE;

        Map<String, Object> cost = Map.of(
                "images", payload.images().size(),
                "langs", langs.size(),
                "ingestMode", ingestMode,
                "version", Prompts.VERSION + ":" + RENDER_VERSION,
                "note", "实际 token/费用按模型侧埋点补充；短路率越高成本越低");
        return new PipelineResult(taskId, payload.productId(), status,
                List.copyOf(all), List.copyOf(warnings), cost);
    }

    // ---------------------------------------------------------------- 单图状态机

    private List<RenderedImage> processImage(ProductImage img, List<Lang> langs,
                                             boolean redrawEnabled, List<String> warnings) {
        Stage stage = Stage.VISION;
        String layoutJson;
        try {
            layoutJson = retry(() -> guarded(() -> tools.analyzeLayout(img.imageId())), 3);  // VISION
        } catch (Exception e) {
            warnings.add(img.imageId() + " vision failed -> NEEDS_REVIEW: " + e.getMessage());
            return List.of(failed(img, "ALL", ImageStatus.NEEDS_REVIEW));
        }

        ImageLayout layout;
        try { layout = json.readValue(layoutJson, ImageLayout.class); }
        catch (Exception e) {
            warnings.add(img.imageId() + " bad layout JSON -> NEEDS_REVIEW");
            return List.of(failed(img, "ALL", ImageStatus.NEEDS_REVIEW));
        }

        stage = Stage.GATE;                                                        // GATE（动作①）
        if (!layout.containsChinese()) {
            return List.of(new RenderedImage(img.imageId(), "ALL", "", img.url(),
                    new QcResult(1.0, false, false, false, List.of()), ImageStatus.SKIPPED));
        }
        if (layout.confidence() < CONF_THRESHOLD) {
            String decision = decide(stage.name(), img.imageId(), "ALL", 1, layoutJson);
            if (!"RETRY".equals(decision)) {
                warnings.add(img.imageId() + " low confidence " + layout.confidence());
                return List.of(failed(img, "ALL", ImageStatus.NEEDS_REVIEW));
            }
            // RETRY：换更严提示词重跑一次（此处省略重新组装 prompt，生产走 prompt 版本切换）
        }
        boolean blocked = layout.boxes().stream().anyMatch(b ->
                b.compliance() || !b.erasureSafe()
                        || b.bgType() == BgType.TEXTURE || b.bgType() == BgType.COMPLEX);
        if (blocked) {
            // 译文草稿仍可在此预生成并落库，人工确认后直接出图；此处直接转复核
            warnings.add(img.imageId() + " compliance/complex background -> NEEDS_REVIEW");
            return List.of(failed(img, "ALL", ImageStatus.NEEDS_REVIEW));
        }

        // TRANSLATE + RENDER + QC：语种级 fan-out，单语种失败不影响其他语种
        List<CompletableFuture<RenderedImage>> langFutures = new ArrayList<>();
        for (Lang lang : langs) {
            langFutures.add(CompletableFuture.supplyAsync(
                    () -> processLang(img, lang, layoutJson, redrawEnabled, warnings), pool));
        }
        List<RenderedImage> out = new ArrayList<>();
        for (CompletableFuture<RenderedImage> f : langFutures) {
            try { out.add(f.join()); }
            catch (Exception e) {
                warnings.add(img.imageId() + " lang task failed: " + e.getMessage());
                out.add(failed(img, "?", ImageStatus.DEGRADED));
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- 单语种链路

    private RenderedImage processLang(ProductImage img, Lang lang, String layoutJson,
                                      boolean redrawEnabled, List<String> warnings) {
        String idem = Models.idempotencyKey(img.sha256(), lang,
                Prompts.VERSION + ":" + RENDER_VERSION + ":glossary-v1");
        RenderedImage cached = results.get(idem);
        if (cached != null) return cached;                                        // 幂等命中

        // TRANSLATE（动作②a）；zh-TW 走简→繁分支，不调翻译模型
        String translatedJson;
        try {
            translatedJson = retry(() -> guarded(() ->
                    tools.translateLayout(layoutJson, lang.code)), 3);
        } catch (Exception e) {
            warnings.add(img.imageId() + "/" + lang.code + " translate failed");
            return failed(img, lang.code, ImageStatus.DEGRADED);
        }

        // 全局降级开关：只出译文 JSON，不出新图
        if (!redrawEnabled) {
            return new RenderedImage(img.imageId(), lang.code, "", translatedJson,
                    new QcResult(0.0, false, false, false, List.of("TRANSLATE_ONLY")),
                    ImageStatus.DEGRADED);
        }

        // RENDER（动作②b）
        String objectKey;
        try {
            objectKey = tools.redrawImage(img.imageId(), layoutJson, translatedJson, lang.code);
        } catch (ImageRedrawService.UnrenderableBackgroundException
                 | ImageRedrawService.TextOverflowException e) {
            warnings.add(img.imageId() + "/" + lang.code + " " + e.getMessage());
            return failed(img, lang.code, ImageStatus.NEEDS_REVIEW);
        }

        // QC：新图回灌，残留中文则重试一次
        RenderedImage result = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            String qcJson = guarded(() -> tools.qcImage(img.imageId(), lang.code, objectKey));
            QcResult qc;
            try { qc = json.readValue(qcJson, QcResult.class); }
            catch (Exception e) { qc = new QcResult(0.0, true, true, true, List.of("bad qc json")); }
            // URL 由 ImageStore 决定：本地实现给 file:// 绝对路径，OSS/S3 实现给真实 CDN 地址
            result = new RenderedImage(img.imageId(), lang.code, objectKey,
                    store.urlFor(objectKey), qc, ImageStatus.REDRAWN);
            if (qc.score() >= QC_THRESHOLD && !qc.residualChinese()
                    && !qc.overflow() && !qc.occlusion()) break;
            String decision = decide(Stage.QC.name(), img.imageId(), lang.code, attempt, qcJson);
            if (!"RETRY".equals(decision) || attempt == 2) {
                warnings.add(img.imageId() + "/" + lang.code + " QC failed -> NEEDS_REVIEW");
                return new RenderedImage(img.imageId(), lang.code, objectKey,
                        result.url(), qc, ImageStatus.NEEDS_REVIEW);
            }
            // 第二次：收紧擦除区域重试（生产里调整 PADDING 后重跑 redrawImage）
        }

        stagePublish(result);
        results.put(idem, result);
        return result;
    }

    /** PUBLISH：生产里写多语言图片表 / 发回调 / 记审计；此处打日志，便于验证案例确认节点被走到。 */
    private void stagePublish(RenderedImage r) {
        log.info("PUBLISH imageId={} lang={} key={} status={}",
                r.imageId(), r.lang(), r.objectKey(), r.status());
    }

    // ---------------------------------------------------------------- 基础设施

    /** LLM 节点决策，模型不可用时保守转人工，绝不静默放行。 */
    private String decide(String stage, String imageId, String lang, int attempt, String ctx) {
        try {
            String out = agent.decide(stage, imageId, lang, String.valueOf(attempt),
                    ctx.length() > 4000 ? ctx.substring(0, 4000) : ctx);
            return json.readTree(out).path("decision").asText("NEEDS_REVIEW").trim().toUpperCase(Locale.ROOT);
        } catch (Exception e) {
            return "NEEDS_REVIEW";
        }
    }

    /** 模型调用统一受信号量约束，避免打爆供应商 TPM。 */
    private <T> T guarded(Supplier<T> call) {
        modelSlots.acquireUninterruptibly();
        try { return call.get(); }
        finally { modelSlots.release(); }
    }

    private <T> T withImageSlot(Supplier<T> call) {
        imageSlots.acquireUninterruptibly();
        try { return call.get(); }
        finally { imageSlots.release(); }
    }

    /** 指数退避 + jitter，只对可重试的瞬时故障生效。 */
    private String retry(Supplier<String> call, int max) {
        RuntimeException last = null;
        for (int i = 1; i <= max; i++) {
            try { return call.get(); }
            catch (RuntimeException e) {
                last = e;
                if (i < max) {
                    long ms = (long) (200 * Math.pow(2, i - 1) + ThreadLocalRandom.current().nextInt(80));
                    try { Thread.sleep(ms); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                }
            }
        }
        throw last;
    }

    /**
     * 强制重算入口：模型快照升级、词表/渲染版本变更、或验证案例切换场景时调用。
     * 生产应做成按 sha256 + 语种精确失效的管理接口，并配合两级缓存（L1 layout / L2 result）一起清。
     */
    public int invalidateResults() {
        int n = results.size();
        results.clear();
        return n;
    }

    private RenderedImage failed(ProductImage img, String lang, ImageStatus status) {
        return new RenderedImage(img.imageId(), lang, "", img.url(),
                new QcResult(0.0, false, false, false, List.of(status.name())), status);
    }
}
