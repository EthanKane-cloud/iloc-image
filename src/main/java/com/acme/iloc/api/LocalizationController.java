package com.acme.iloc.api;

import com.acme.iloc.compliance.ComplianceInterceptor;
import com.acme.iloc.demo.DemoFixtures;
import com.acme.iloc.demo.DemoScenario;
import com.acme.iloc.demo.LocalDiskImageStore;
import com.acme.iloc.demo.ScriptedChatModel;
import com.acme.iloc.model.Models.ComplianceHit;
import com.acme.iloc.model.Models.Lang;
import com.acme.iloc.model.Models.PipelineResult;
import com.acme.iloc.review.ReviewSink;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * HTTP 触发入口。四种触发方式里唯一直给外部联调用的：
 *
 *   POST /api/v1/localization/tasks       异步提交（返回 202 + taskId），MQ / 定时任务也复用同一门面
 *   GET  /api/v1/localization/tasks/{id}   查任务状态与结果
 *   POST /api/v1/localization/tasks/sync  同步跑真实商品 JSON（联调/小流量）
 *   POST /api/v1/localization/demo        零密钥验证案例（fixture 图 + 脚本化模型，成品落 out/）
 *
 * 请求体就是上游原始的「商品 JSON」，不额外包一层；语种、重绘开关放 query，
 * 这样 MQ 消息体、HTTP body、定时任务读到的 payload 是同一份，不需要转换。
 */
@RestController
@RequestMapping("/api/v1/localization")
public class LocalizationController {

    private final LocalizationTrigger trigger;
    private final ObjectProvider<ScriptedChatModel> mockModel;
    private final ObjectProvider<LocalDiskImageStore> diskStore;
    private final ComplianceInterceptor compliance;
    private final ReviewSink reviewSink;
    /** 只用于 /review/config 自检展示，去掉查询串，绝不返回账号密码。 */
    private final String dbTarget;

    public LocalizationController(LocalizationTrigger trigger,
                                   ObjectProvider<ScriptedChatModel> mockModel,
                                   ObjectProvider<LocalDiskImageStore> diskStore,
                                   ComplianceInterceptor compliance,
                                   ReviewSink reviewSink,
                                   @Value("${spring.datasource.url:}") String dbUrl) {
        this.trigger = trigger;
        this.mockModel = mockModel;
        this.diskStore = diskStore;
        this.compliance = compliance;
        this.reviewSink = reviewSink;
        this.dbTarget = dbUrl == null || dbUrl.isBlank() ? "n/a" : dbUrl.split("\\?")[0];
    }

    public record DemoResult(String scenario, List<String> langs, PipelineResult result,
                             List<String> outputFiles, List<String> sourceFiles,
                             Map<String, Object> modelCalls,
                             Map<String, Integer> cacheReset, String outDir) {}
    public record ScenarioDesc(String name, String expect, String verify) {}

    /** 异步提交：唯一对外的生产触发口，幂等由 dedupKey 保证。 */
    @PostMapping(value = "/tasks", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> submit(@RequestBody String productJson,
                                     @RequestParam(defaultValue = "en,ru,ko,ja,zh-TW") String langs,
                                     @RequestParam(defaultValue = "true") boolean redraw,
                                     @RequestParam(required = false) String dedupKey,
                                     @RequestParam(defaultValue = "http") String source) {
        List<Lang> ls = parseLangs(langs);
        String id = trigger.submit(dedupKey, productJson, ls, redraw, source);
        return ResponseEntity.accepted().body(Map.of(
                "taskId", id, "status", "QUEUED",
                "statusUrl", "/api/v1/localization/tasks/" + id));
    }

    @GetMapping("/tasks/{taskId}")
    public ResponseEntity<?> query(@PathVariable String taskId) {
        LocalizationTrigger.TaskView v = trigger.query(taskId);
        return v == null ? ResponseEntity.status(404).body(Map.of("error", "unknown taskId: " + taskId))
                         : ResponseEntity.ok(v);
    }

    @GetMapping("/tasks")
    public List<LocalizationTrigger.TaskView> list() { return trigger.list(); }

    /** 同步跑真实商品 JSON：注意 ProductPayloadParser 会校验 https + host 白名单。 */
    @PostMapping(value = "/tasks/sync", consumes = MediaType.APPLICATION_JSON_VALUE)
    public PipelineResult sync(@RequestBody String productJson,
                               @RequestParam(defaultValue = "en,ru,ko,ja,zh-TW") String langs,
                               @RequestParam(defaultValue = "true") boolean redraw) {
        return trigger.runSync(productJson, parseLangs(langs), redraw);
    }

    /** 零密钥验证案例：不需要外网、不需要 OSS、不需要百炼 Key。 */
    @PostMapping("/demo")
    public ResponseEntity<?> demo(@RequestParam(value = "case", defaultValue = "ok") String scenario,
                                  @RequestParam(defaultValue = "en,ru,ko,ja,zh-TW") String langs,
                                  @RequestParam(defaultValue = "true") boolean redraw) {
        ScriptedChatModel mock = mockModel.getIfAvailable();
        LocalDiskImageStore disk = diskStore.getIfAvailable();
        if (mock == null || disk == null) {
            return ResponseEntity.status(409).body(Map.of(
                    "error", "demo 仅在 mock profile 可用；当前是 bailian profile",
                    "hint", "去掉 --spring.profiles.active=bailian 后重启"));
        }

        final DemoScenario sc;
        try { sc = DemoScenario.parse(scenario); }
        catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of(
                    "error", e.getMessage(), "available", DemoScenario.names()));
        }
        String shortId = UUID.randomUUID().toString().substring(0, 6);
        String caseDir = "case-" + sc.name().toLowerCase(Locale.ROOT) + "-" + shortId;
        disk.beginCase(caseDir);       // 每个案例独立目录，互不覆盖，且把原图一并落盘便于对比
        mock.reset(sc);
        Map<String, Integer> reset = trigger.resetForDemo();

        List<Lang> ls = parseLangs(langs);
        String taskId = "demo-" + sc.name().toLowerCase(Locale.ROOT) + "-" + shortId;
        PipelineResult result = trigger.runParsedSync(taskId, DemoFixtures.payload(), ls, redraw);

        return ResponseEntity.ok(new DemoResult(sc.name(),
                ls.stream().map(l -> l.code).toList(), result,
                disk.publishedFiles(), disk.sourceFiles(), mock.stats(), reset, disk.outDir()));
    }

    @GetMapping("/demo/scenarios")
    public List<ScenarioDesc> scenarios() {
        return Arrays.stream(DemoScenario.values())
                .map(s -> new ScenarioDesc(s.name().toLowerCase(Locale.ROOT), s.expect, s.verify))
                .toList();
    }

    /** 运营查看非法文字打标：默认由 DbReviewSink 从 iloc_compliance_hit 查询。 */
    @GetMapping("/review/hits")
    public ResponseEntity<?> reviewHits(@RequestParam(defaultValue = "200") int limit) {
        try {
            List<ComplianceHit> hits = reviewSink.list(limit).stream()
                    .flatMap(r -> r.complianceHits().stream()).toList();
            return ResponseEntity.ok(Map.of(
                    "store", reviewSink.storeType(),
                    "count", hits.size(),
                    "hits", hits));
        } catch (Exception e) {
            return reviewDbUnavailable(e);
        }
    }

    /** 复核记录（含 BLOCKED / UNTOUCHED / NEEDS_REVIEW 留痕），默认读 MySQL。 */
    @GetMapping("/review/records")
    public ResponseEntity<?> reviewRecords(@RequestParam(defaultValue = "100") int limit) {
        try {
            return ResponseEntity.ok(Map.of(
                    "store", reviewSink.storeType(),
                    "records", reviewSink.list(limit)));
        } catch (Exception e) {
            return reviewDbUnavailable(e);
        }
    }

    /** DB 不可达时显式 503，不返回空数组让运营误以为「没有待复核任务」。 */
    private ResponseEntity<?> reviewDbUnavailable(Exception e) {
        return ResponseEntity.status(503).body(Map.of(
                "store", reviewSink.storeType(),
                "error", "review DB unavailable: " + e.getMessage(),
                "hint", "检查 ILOC_DB_* 环境变量、MySQL 连通性，以及 db/review_schema.sql 是否已执行"));
    }

    /** 启动自检：规则版本、规则条数、生效开关、复核存储类型、DB 目标（不含凭据）。 */
    @GetMapping("/review/config")
    public Map<String, Object> reviewConfig() {
        return Map.of(
                "complianceEnabled", compliance.isEnabled(),
                "rulesVersion", compliance.version(),
                "rules", compliance.ruleCount(),
                "useModelFlag", compliance.isUseModelFlag(),
                "reviewStore", reviewSink.storeType(),
                "dbTarget", dbTarget);
    }

    private static List<Lang> parseLangs(String s) {
        if (s == null || s.isBlank()) return List.of(Lang.EN);
        return Arrays.stream(s.split(",")).map(String::trim).filter(x -> !x.isEmpty())
                .map(Lang::of).toList();
    }
}
