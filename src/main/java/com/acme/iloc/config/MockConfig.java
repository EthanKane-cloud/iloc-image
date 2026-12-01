package com.acme.iloc.config;

import com.acme.iloc.demo.ScriptedChatModel;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * mock profile 的模型装配：用脚本化模型顶替百炼的两个 ChatModel bean。
 *
 * bean 名保持 visionModel / textModel，AgentConfig 的 @Qualifier 与
 * LangChain4jMultimodalClient 的构造函数都不需要改一行 —— 这正是
 * 「模型层收敛到 MultimodalClient 后面」这个设计带来的可替换性。
 *
 * ScriptedChatModel 故意不 implements ChatModel：否则 Spring 容器里会多出
 * 一个 ChatModel 候选 bean，按类型注入时容易和三处的 @Qualifier 打架。
 * 这里用两个薄包装把 doChat/chat 都转发给同一个脚本对象，调用统计才准确。
 */
@Configuration
@Profile("mock")
public class MockConfig {

    @Bean
    public ScriptedChatModel scriptedChatModel() {
        return new ScriptedChatModel();
    }

    @Bean("visionModel")
    public ChatModel visionModel(ScriptedChatModel script) { return wrap(script); }

    @Bean("textModel")
    public ChatModel textModel(ScriptedChatModel script) { return wrap(script); }

    private static ChatModel wrap(ScriptedChatModel script) {
        return new ChatModel() {
            @Override public ChatResponse chat(ChatRequest r) { return script.respond(r); }
            @Override public ChatResponse doChat(ChatRequest r) { return script.respond(r); }
        };
    }
}
