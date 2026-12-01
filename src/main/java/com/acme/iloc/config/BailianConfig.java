package com.acme.iloc.config;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import java.time.Duration;

/**
 * 阿里百炼（DashScope）模型装配 —— 整合版落地代码。
 *
 * 唯一稳妥的视觉路径：百炼 OpenAI 兼容模式 + LangChain4j OpenAiChatModel。
 * 不要用 langchain4j-community-dashscope 的 QwenChatModel 承担 ImageContent，
 * 该模块基于 DashScope Java SDK，多模态支持没有证据。
 *
 * bean 名必须是 visionModel / textModel：AgentConfig 用 @Qualifier 注入它们，
 * 分别交给 LangChain4jMultimodalClient 与 LocalizationAgent。
 *
 * 版本基线：LangChain4j 1.24.1（真实依赖 javap 校验）。
 *  - 模型接口是 dev.langchain4j.model.chat.ChatModel，不是 0.3x 的 ChatLanguageModel。
 *  - builder 上 .responseFormat("json_object") 在 1.24.1 依然存在，无需改写成
 *    ChatRequest / OpenAiChatRequestParameters；若要按请求覆盖，用 ChatRequest.builder()
 *    .responseFormat(ResponseFormat.builder().type(JSON).build())。
 *  - responseFormat 是 bean 级默认值，vision / 翻译 / 决策都要求 JSON，方向一致。
 *
 * 百炼注意：
 *  - json_object 要求提示词含「JSON」字样（Prompts.VISION_LAYOUT 已满足）；
 *    json_schema 在图像输入下不支持/自动降级，结构校验在 Java 侧做。
 *  - VL 结构化输出仅非思考模式稳定，不要开 enable_thinking。
 *  - 不要设 max_tokens 截断，会产出非法 JSON；用 max_completion_tokens 并留足余量。
 *  - 国内通用 baseUrl 与北京/新加坡 workspace 地址不同、Key 不通用，base-url 必须可配置。
 */
@Configuration
@Profile("bailian")   // 默认走 mock，零密钥可跑通全链路；加 --spring.profiles.active=bailian 才真调百炼
public class BailianConfig {

    @Bean("visionModel")
    public ChatModel visionModel(
            @Value("${iloc.bailian.api-key}") String apiKey,
            @Value("${iloc.bailian.base-url}") String baseUrl,
            @Value("${iloc.bailian.vision-model:qwen3-vl-plus}") String modelName) {
        return OpenAiChatModel.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .modelName(modelName)              // 建议锁定快照版本号，避免模型升级导致坐标漂移
                .temperature(0.2)                  // 结构化抽取用低温
                .timeout(Duration.ofSeconds(60))    // 图片链路耗时更长
                .responseFormat("json_object")     // 1.24.1 builder 仍支持；提示词必须含 JSON 字样
                .build();
    }

    @Bean("textModel")
    public ChatModel textModel(
            @Value("${iloc.bailian.api-key}") String apiKey,
            @Value("${iloc.bailian.base-url}") String baseUrl,
            @Value("${iloc.bailian.text-model:qwen-plus}") String modelName) {
        return OpenAiChatModel.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .modelName(modelName)              // 翻译 / Agent 节点决策，纯文本
                .temperature(0.3)
                .timeout(Duration.ofSeconds(30))
                .responseFormat("json_object")     // Agent 决策器同样要求输出 JSON，方向一致
                .build();
    }
}
