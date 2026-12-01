package com.acme.iloc.api;

import com.acme.iloc.agent.LocalizationTools;
import com.acme.iloc.model.Models.Lang;
import com.acme.iloc.model.Models.PipelineResult;
import com.acme.iloc.model.Models.TaskStatus;
import com.acme.iloc.orchestrator.ImageLocalizationOrchestrator;
import com.acme.iloc.parse.ProductPayloadParser.ParsedPayload;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

/**
 * 触发门面：所有触发源（HTTP / MQ / 定时任务 / CLI）唯一的下游。
 *
 * 把「谁触发」和「怎么跑」解耦：触发源只负责把商品 JSON 和语种列表递过来，
 * 幂等去重、异步化、任务状态机、结果留存统一在这里。
 * 生产把 tasks / dedup 两张内存表换成 Redis + DB 任务表即可，Orchestrator 一行不用改。
 *
 * 注意：这里用独立的 triggerPool，不复用 ilocPool —— Orchestrator 内部会在 ilocPool
 * 上做 supplyAsync + join，若外层再占同一池会形成嵌套等待，高并发下有饥饿风险。
 */
@Service
public class LocalizationTrigger {

    private static final Logger log = LoggerFactory.getLogger(LocalizationTrigger.class);

    public record TaskView(String taskId, String dedupKey, String source, String status,
                           long submittedAt, Long finishedAt, PipelineResult result) {}

    private final ImageLocalizationOrchestrator orchestrator;
    private final LocalizationTools tools;
    private final ConcurrentMap<String, TaskView> tasks = new ConcurrentHashMap<>();
    /** 外部事件 id / 业务幂等键 → taskId。MQ 重复投递、上游重试都不会二次计费。 */
    private final ConcurrentMap<String, String> dedup = new ConcurrentHashMap<>();
    private final ExecutorService triggerPool = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "iloc-trigger");
        t.setDaemon(true);
        return t;
    });

    public LocalizationTrigger(ImageLocalizationOrchestrator orchestrator, LocalizationTools tools) {
        this.orchestrator = orchestrator;
        this.tools = tools;
    }

    /**
     * 异步提交（HTTP 202 / MQ 消费者 / 定时批量都走这个）。
     *
     * @param dedupKey 业务幂等键，传空则按「商品 JSON + 语种 + 重绘开关」自动算
     * @return taskId，重复提交返回首次的 taskId，不重复执行
     */
    public String submit(String dedupKey, String productJson, List<Lang> langs,
                         boolean redrawEnabled, String source) {
        String key = (dedupKey == null || dedupKey.isBlank())
                ? fingerprint(productJson, langs, redrawEnabled) : dedupKey;
        String existing = dedup.get(key);
        if (existing != null) {
            log.info("dedup hit key={} -> taskId={} (skip re-run)", key, existing);
            return existing;
        }
        String taskId = "T" + UUID.randomUUID().toString().substring(0, 10);
        String raced = dedup.putIfAbsent(key, taskId);
        if (raced != null) return raced;

        long now = System.currentTimeMillis();
        tasks.put(taskId, new TaskView(taskId, key, source, "QUEUED", now, null, null));
        triggerPool.submit(() -> {
            tasks.put(taskId, new TaskView(taskId, key, source, "RUNNING", now, null, null));
            PipelineResult r;
            try {
                r = orchestrator.run(taskId, productJson, langs, redrawEnabled);
            } catch (Exception e) {
                log.error("task {} crashed", taskId, e);
                r = new PipelineResult(taskId, "?", TaskStatus.FAILED, List.of(),
                        List.of("trigger crashed: " + e.getMessage()), Map.of(), List.of());
            }
            String st = r.status().name();
            tasks.put(taskId, new TaskView(taskId, key, source, st, now, System.currentTimeMillis(), r));
            log.info("task {} finished status={} images={}", taskId, st, r.images().size());
        });
        return taskId;
    }

    /** 同步执行真实商品 JSON（联调用，生产不建议在请求线程里跑）。 */
    public PipelineResult runSync(String productJson, List<Lang> langs, boolean redrawEnabled) {
        return orchestrator.run("sync-" + UUID.randomUUID().toString().substring(0, 8),
                productJson, langs, redrawEnabled);
    }

    /**
     * 同步执行已解析的图片载荷：验证案例 / 单元测试 / 图片已在内存的内部调用。
     * 绕过 URL 下载，其余状态机完全一致。
     */
    public PipelineResult runParsedSync(String taskId, ParsedPayload payload,
                                        List<Lang> langs, boolean redrawEnabled) {
        return orchestrator.runParsed(taskId, payload, langs, redrawEnabled);
    }

    /**
     * 验证案例切换场景前调用：清掉两级幂等缓存，否则第二次 demo 会命中上次结果，
     * 既不重新出图也拿不到新的版面（layoutCache 的 key 只有 imageId + 提示词版本）。
     * 生产里对应「模型/词表版本升级后的强制重算」运营能力。
     */
    public Map<String, Integer> resetForDemo() {
        return Map.of("layoutCacheCleared", tools.invalidateLayoutCache(),
                      "resultCacheCleared", orchestrator.invalidateResults());
    }

    public TaskView query(String taskId) { return tasks.get(taskId); }

    public List<TaskView> list() {
        List<TaskView> v = new ArrayList<>(tasks.values());
        v.sort(Comparator.comparingLong(TaskView::submittedAt).reversed());
        return v;
    }

    private static String fingerprint(String productJson, List<Lang> langs, boolean redraw) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(
                    (productJson + "|" + langs + "|" + redraw).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d).substring(0, 24);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @PreDestroy
    public void close() { triggerPool.shutdownNow(); }
}
