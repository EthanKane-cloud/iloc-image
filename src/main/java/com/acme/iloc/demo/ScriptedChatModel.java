package com.acme.iloc.demo;

import dev.langchain4j.data.message.*;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 脚本化「模型」：按提示词内容返回预设 JSON，替代百炼 Qwen-VL / Qwen-Plus。
 *
 * 存在的意义：把「Agent 编排是否跑对」和「模型是否准」这两件事分开验证。
 * 没有 API Key、没有外网、没有 OSS 也能把 VISION → GATE → TRANSLATE → RENDER → QC
 * → PUBLISH 全链路走完，并且能精确统计每类模型调用的次数（这是短路与缓存的验收依据）。
 *
 * 生产不加载这个类（只在 mock profile 装配）。它模拟的是模型输出，不是模型能力：
 * 中文判定召回率、bbox 精度、译文质量这些仍然必须按 POC 清单用真实图片和百炼实测。
 */
public class ScriptedChatModel {

    private static final Pattern BOX_ID = Pattern.compile("\"id\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern TARGET_LANG = Pattern.compile("处理为\\s*(英文|俄文|韩文|日文|繁体中文)");

    private final AtomicReference<DemoScenario> scenario = new AtomicReference<>(DemoScenario.OK);
    private final ConcurrentMap<String, AtomicInteger> calls = new ConcurrentHashMap<>();

    private static final Map<String, Map<String, String>> TRANSLATIONS = Map.of(
            "en", Map.of("b1", "Limited Time Deal", "b2", "Free Shipping"),
            "ru", Map.of("b1", "Скидка сегодня", "b2", "Бесплатная доставка"),
            "ko", Map.of("b1", "기간 한정 할인", "b2", "무료 배송"),
            "ja", Map.of("b1", "期間限定セール", "b2", "送料無料"));

    public void reset(DemoScenario s) {
        scenario.set(s == null ? DemoScenario.OK : s);
        calls.clear();
    }

    public Map<String, Object> stats() {
        return Map.of(
                "visionCalls", count("visionCalls"),
                "textCalls", count("textCalls"),
                "qcCalls", count("qcCalls"),
                "decisionCalls", count("decisionCalls"),
                "unclassifiedCalls", count("unclassifiedCalls"),
                "total", calls.values().stream().mapToInt(AtomicInteger::get).sum());
    }

    /** 被 MockConfig 包装成 ChatModel 后，所有 chat(...) / doChat(...) 最终落到这里。 */
    public ChatResponse respond(ChatRequest request) {
        StringBuilder sb = new StringBuilder();
        boolean hasImage = false;
        for (ChatMessage m : request.messages()) {
            if (m instanceof SystemMessage sm) {
                sb.append(sm.text()).append('\n');
            } else if (m instanceof UserMessage um) {
                for (Content c : um.contents()) {
                    if (c instanceof TextContent t) sb.append(t.text()).append('\n');
                    else if (c instanceof ImageContent) hasImage = true;
                }
            } else if (m instanceof AiMessage am) {
                sb.append(am.text()).append('\n');
            }
        }
        String prompt = sb.toString();

        String reply;
        if (hasImage && prompt.contains("版面分析器")) {
            bump("visionCalls");
            reply = layout();
        } else if (hasImage && prompt.contains("质检")) {
            bump("qcCalls");
            reply = qc();
        } else if (prompt.contains("节点决策器")) {
            bump("decisionCalls");
            reply = decision(prompt);
        } else if (prompt.contains("本地化专家")) {
            bump("textCalls");
            reply = translate(prompt);
        } else {
            bump("unclassifiedCalls");
            reply = "{\"decision\":\"NEEDS_REVIEW\",\"reason\":\"unclassified prompt\"}";
        }
        return ChatResponse.builder().aiMessage(AiMessage.from(reply)).build();
    }

    // ------------------------------------------------------------------ 动作① 版面 + 中文判定

    private String layout() {
        DemoScenario sc = scenario.get();
        if (sc == DemoScenario.SKIP) {
            return """
                {"imageId":"demo_main","containsChinese":false,"confidence":0.98,
                 "imageDesc":"白底商品图，未发现中文字符","boxes":[]}
                """;
        }
        // bbox 为 0-1000 归一化：对应 fixture 900x600 的左上两处文字
        // COMPLEX → 中文压在复杂花纹上（按口径不处理）；ILLEGAL → 文案命中非法词清单（拦截打标）
        String b2Text = sc == DemoScenario.ILLEGAL ? "全网最低价 第一" : "包邮";
        String b2Extra = sc == DemoScenario.COMPLEX
                ? "\"bgType\":\"COMPLEX\",\"compliance\":false,\"erasureSafe\":false,"
                : "\"bgType\":\"SOLID\",\"compliance\":false,\"erasureSafe\":true,";
        return """
            {"imageId":"demo_main","containsChinese":true,"confidence":0.96,
             "imageDesc":"白底商品图，左上促销标题与副标题，右侧为商品主体",
             "boxes":[
               {"id":"b1","bbox":[60,70,430,150],"text":"限时直降",
                "bgType":"SOLID","textColorHex":"#B22222","align":"LEFT","fontSizePx":44,
                "erasureSafe":true,"compliance":false,"ocrConfidence":0.97,
                "needsContrastBoost":false},
               {"id":"b2","bbox":[60,190,430,250],"text":"%s",
                %s"textColorHex":"#333333","align":"LEFT","fontSizePx":36,
                "ocrConfidence":0.95,"needsContrastBoost":false}
             ]}
            """.formatted(b2Text, b2Extra);
    }

    // ------------------------------------------------------------------ 动作② 翻译

    private String translate(String prompt) {
        Matcher m = TARGET_LANG.matcher(prompt);
        String code = switch (m.find() ? m.group(1) : "英文") {
            case "俄文" -> "ru";
            case "韩文" -> "ko";
            case "日文" -> "ja";
            case "繁体中文" -> "zh-TW";
            default -> "en";
        };
        Map<String, String> table = TRANSLATIONS.getOrDefault(code, Map.of());

        // boxId 从提示词内嵌的版面 JSON 里提取，保证与动作① 一一对应
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        Matcher idsM = BOX_ID.matcher(prompt);
        while (idsM.find()) ids.add(idsM.group(1));
        if (ids.isEmpty()) ids.addAll(List.of("b1", "b2"));

        StringBuilder out = new StringBuilder("{\"boxes\":[");
        int i = 0;
        for (String id : ids) {
            if (i++ > 0) out.append(',');
            out.append("{\"boxId\":\"").append(id).append("\",\"text\":\"")
               .append(table.getOrDefault(id, "OK")).append("\"}");
        }
        return out.append("]}").toString();
    }

    // ------------------------------------------------------------------ 质检 / 决策

    private String qc() {
        if (scenario.get() == DemoScenario.QC_FAIL) {
            return """
                {"score":0.52,"residualChinese":true,"overflow":false,
                 "occlusion":false,"issues":["左上促销条疑似残留中文"]}
                """;
        }
        return """
            {"score":0.96,"residualChinese":false,"overflow":false,
             "occlusion":false,"issues":[]}
            """;
    }

    private String decision(String prompt) {
        boolean firstAttempt = prompt.contains("attempt=1");
        return firstAttempt
                ? "{\"decision\":\"RETRY\",\"reason\":\"首次失败可重试\"}"
                : "{\"decision\":\"NEEDS_REVIEW\",\"reason\":\"重试仍不合格\"}";
    }

    private void bump(String name) { calls.computeIfAbsent(name, k -> new AtomicInteger()).incrementAndGet(); }

    private int count(String name) {
        AtomicInteger n = calls.get(name);
        return n == null ? 0 : n.get();
    }
}
