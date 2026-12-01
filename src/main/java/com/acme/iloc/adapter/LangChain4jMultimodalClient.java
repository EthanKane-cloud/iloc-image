package com.acme.iloc.adapter;

import com.acme.iloc.model.MultimodalClient;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;

import java.util.Base64;

/**
 * LangChain4j 适配实现。
 *
 * 版本基线：LangChain4j 1.24.1（真实 Maven 依赖 javap 校验）。
 * 1.x 的模型接口是 dev.langchain4j.model.chat.ChatModel，ChatResponse 在
 * dev.langchain4j.model.chat.response 包；0.3x 的 ChatLanguageModel 已不存在。
 * chat(ChatMessage...) 仍是 default 方法，所以差异只落在 call() 一个私有方法里，
 * 升级框架时改这里，不扩散到 Agent / 编排层。
 *
 * 选 Spring AI 分支时，本类换成 ChatClient + Media(MimeType, Resource) 即可，
 * MultimodalClient 接口以上全部不动。
 */
public class LangChain4jMultimodalClient implements MultimodalClient {

    private final ChatModel visionModel;
    private final ChatModel textModel;

    public LangChain4jMultimodalClient(ChatModel visionModel, ChatModel textModel) {
        this.visionModel = visionModel;
        this.textModel = textModel;
    }

    @Override
    public String vision(byte[] image, String mimeType, String prompt) {
        String b64 = Base64.getEncoder().encodeToString(image);
        UserMessage msg = UserMessage.from(
                ImageContent.from(b64, mimeType),
                TextContent.from(prompt));
        return call(visionModel, msg);
    }

    @Override
    public String text(String prompt) {
        return call(textModel, UserMessage.from(prompt));
    }

    @Override
    public String qc(byte[] renderedImage, String mimeType, String lang, String prompt) {
        String b64 = Base64.getEncoder().encodeToString(renderedImage);
        UserMessage msg = UserMessage.from(
                ImageContent.from(b64, mimeType),
                TextContent.from(prompt));
        return call(visionModel, msg);
    }

    private String call(ChatModel model, UserMessage msg) {
        AiMessage ai = model.chat(msg).aiMessage();
        return stripCodeFence(ai.text());
    }

    /** 模型偶尔还是会裹 ```json ... ```，统一剥掉再交给 Jackson。 */
    static String stripCodeFence(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.startsWith("```")) {
            s = s.replaceFirst("^```[a-zA-Z]*\\s*", "").replaceFirst("\\s*```$", "");
        }
        return s.trim();
    }
}
