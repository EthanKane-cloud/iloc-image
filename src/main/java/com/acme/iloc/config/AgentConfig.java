package com.acme.iloc.config;

import com.acme.iloc.adapter.LangChain4jMultimodalClient;
import com.acme.iloc.agent.LocalizationAgent;
import com.acme.iloc.agent.LocalizationTools;
import com.acme.iloc.model.Models.ImageStore;
import com.acme.iloc.model.MultimodalClient;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.tool.ToolArgumentsErrorHandler;
import dev.langchain4j.service.tool.ToolExecutionErrorHandler;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.*;

/**
 * 装配层：把「状态机直调的工具」和「LLM 可见的只读工具」分开注册。
 *
 * 两个 ChatModel bean（visionModel / textModel）按 profile 提供：
 * mock → MockConfig 的脚本化模型；bailian → BailianConfig 的百炼 OpenAI 兼容模式。
 * 这里用 @Qualifier 按名字注入，不看实现类。
 * LangChain4j 1.x 装配方法为 AiServices.builder(...).chatModel(...)，
 * 0.3x 的 chatLanguageModel(...) 在 1.x 已移除。
 * 换 Spring AI 时本类换成 ChatClient.builder().defaultTools(...)。
 */
@Configuration
public class AgentConfig {

    @Bean
    public LocalizationAgent localizationAgent(
            @Qualifier("textModel") ChatModel textModel,
            LocalizationTools tools) {
        return AiServices.builder(LocalizationAgent.class)
                .chatModel(textModel)
                .tools(tools.readOnlyView())   // 只挂只读工具，杜绝 LLM 自主触发副作用
                // 显式声明工具错误处理（LangChain4j 1.24.1 起默认值即将变更，且默认会把
                // 工具异常原文发给模型厂商，可能泄露文件路径/SQL/内部服务信息）。
                // 只有实现 ToolErrorVisibleToLlm 的异常才会把脱敏文案交给 LLM，其余直接失败，
                // 由编排层的 decide() catch 后保守转 NEEDS_REVIEW。
                .toolArgumentsErrorHandler(ToolArgumentsErrorHandler.sendExceptionMessageToLlm())
                .toolExecutionErrorHandler(ToolExecutionErrorHandler.failInvocationUnlessVisibleToLlm())
                .build();
    }

    @Bean
    public MultimodalClient multimodalClient(
            @Qualifier("visionModel") ChatModel visionModel,
            @Qualifier("textModel") ChatModel textModel) {
        return new LangChain4jMultimodalClient(visionModel, textModel);
    }

    /**
     * 非 mock profile 的默认 ImageStore：内存读写 + 本地落盘。
     *
     * 本地开发/联调时把成品 PNG 与原图写到工程 out/ 下，urlFor() 返回可直接打开的 file:// 绝对路径，
     * 不再给一个永远访问不了的 https://cdn.example.com/... 占位地址。
     * 生产必须替换为 OSS/S3 客户端（urlFor 返回真实 CDN URL），或把 local-enabled 置 false。
     * mock profile 下由 LocalDiskImageStore 接管，成品按案例目录落盘。
     */
    @Bean
    @Profile("!mock")
    public ImageStore imageStore(
            @Value("${iloc.publish.out-dir:out}") String outDir,
            @Value("${iloc.publish.local-enabled:true}") boolean localEnabled) {
        return new InMemoryImageStore(Paths.get(outDir), localEnabled);
    }

    @Bean(destroyMethod = "shutdown")
    public ExecutorService ilocPool() {
        return new ThreadPoolExecutor(8, 32, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(512),
                new ThreadFactory() {
                    private int n = 0;
                    @Override public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "iloc-" + (++n));
                        t.setDaemon(true);
                        return t;
                    }
                },
                new ThreadPoolExecutor.CallerRunsPolicy());
    }

    /** 上线时整体替换成 OSS/S3 实现即可，Orchestrator 与 RenderedImage 一行不用改。 */
    public static class InMemoryImageStore implements ImageStore {
        private final ConcurrentMap<String, byte[]> blobs = new ConcurrentHashMap<>();
        private final ConcurrentMap<String, String> mimes = new ConcurrentHashMap<>();
        private final Path root;
        private final boolean localEnabled;

        public InMemoryImageStore(Path root, boolean localEnabled) {
            this.root = root.toAbsolutePath().normalize();
            this.localEnabled = localEnabled;
        }

        @Override public void putSource(String id, byte[] bytes, String mime) {
            blobs.put("src:" + id, bytes);
            mimes.put(id, mime);
            if (localEnabled) {
                String ext = mime != null && mime.contains("png") ? "png" : "jpg";
                write(safeResolve(root, "source/" + id + "." + ext), bytes);
            }
        }
        @Override public byte[] getSource(String id) { return blobs.get("src:" + id); }
        @Override public String getMime(String id) { return mimes.getOrDefault(id, "image/png"); }

        @Override public String publish(String objectKey, byte[] bytes, String mime) {
            blobs.put(objectKey, bytes);
            if (localEnabled) write(safeResolve(root, objectKey), bytes);
            return objectKey;
        }
        @Override public byte[] fetch(String objectKey) { return blobs.get(objectKey); }

        @Override public String urlFor(String objectKey) {
            return localEnabled ? safeResolve(root, objectKey).toUri().toString()
                               : ImageStore.super.urlFor(objectKey);
        }

        /** 拒绝 ../ 路径穿越：objectKey 内含上游可控的 imageId，不能直接拼进磁盘路径。 */
        private static Path safeResolve(Path root, String relative) {
            Path base = root.toAbsolutePath().normalize();
            Path p = base.resolve(relative).normalize();
            if (!p.startsWith(base)) {
                throw new IllegalArgumentException("unsafe object key: " + relative);
            }
            return p;
        }

        private static void write(Path file, byte[] bytes) {
            try {
                Files.createDirectories(file.getParent());
                Files.write(file, bytes);
            } catch (IOException e) {
                throw new UncheckedIOException("cannot publish image locally: " + file, e);
            }
        }
    }
}
