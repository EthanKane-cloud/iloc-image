package com.acme.iloc.orchestrator;

import com.acme.iloc.agent.LocalizationAgent;
import com.acme.iloc.agent.LocalizationTools;
import com.acme.iloc.compliance.ComplianceInterceptor;
import com.acme.iloc.compliance.ComplianceRule;
import com.acme.iloc.compliance.ComplianceRuleSet;
import com.acme.iloc.model.Models.ImageStatus;
import com.acme.iloc.model.Models.ImageStore;
import com.acme.iloc.model.Models.Lang;
import com.acme.iloc.model.Models.PipelineResult;
import com.acme.iloc.model.Models.ProductImage;
import com.acme.iloc.model.Models.TaskStatus;
import com.acme.iloc.parse.ProductPayloadParser;
import com.acme.iloc.review.InMemoryReviewSink;
import com.acme.iloc.review.ReviewSink;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** 验证 2026-12-01 拍板的两条 GATE 口径：复杂背景不处理、非法文字拦截并打标。 */
class GatePolicyTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static ProductImage image() {
        return new ProductImage("im_0", "https://cdn.example.com/origin.png", "main", 0,
                new byte[]{1, 2, 3}, "sha-test", 900, 600, "image/png", "png");
    }

    private static ProductPayloadParser.ParsedPayload payload() {
        return new ProductPayloadParser.ParsedPayload("SKU-1", Map.of(), List.of(image()), List.of());
    }

    private static ComplianceRuleSet rules() {
        return new ComplianceRuleSet("compliance-v1", List.of(
                new ComplianceRule("AD_LAW", "广告法绝对化用语", "BLOCK",
                        List.of("全网最低", "第一"), "",
                        "绝对化表述", "删除或改写", "广告法", true)));
    }

    private static String layoutJson(String text, String bgType, boolean erasureSafe) {
        return """
                {"imageId":"im_0","containsChinese":true,"confidence":0.96,"imageDesc":"test",
                 "boxes":[{"id":"b1","bbox":[60,70,430,150],"text":"%s",
                 "bgType":"%s","textColorHex":"#000000","align":"LEFT","fontSizePx":40,
                 "erasureSafe":%s,"compliance":false,"ocrConfidence":0.95,
                 "needsContrastBoost":false}]}
                """.formatted(text, bgType, erasureSafe);
    }

    private PipelineResult run(String layout, LocalizationTools tools, ReviewSink sink) {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            ImageLocalizationOrchestrator orchestrator = new ImageLocalizationOrchestrator(
                    mock(ProductPayloadParser.class), tools, mock(LocalizationAgent.class),
                    mock(ImageStore.class), JSON,
                    new ComplianceInterceptor(true, false, rules()), sink, pool);
            return orchestrator.runParsed("T1", payload(), List.of(Lang.EN), true);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void complexBackgroundIsLeftUntouchedWithoutTranslation() {
        LocalizationTools tools = mock(LocalizationTools.class);
        when(tools.analyzeLayout("im_0"))
                .thenReturn(layoutJson("包邮", "COMPLEX", false));
        InMemoryReviewSink sink = new InMemoryReviewSink();

        PipelineResult r = run("", tools, sink);

        assertEquals(1, r.images().size());
        assertEquals(ImageStatus.UNTOUCHED, r.images().get(0).status());
        assertEquals("https://cdn.example.com/origin.png", r.images().get(0).url());
        assertEquals(TaskStatus.DONE, r.status());
        assertTrue(r.complianceHits().isEmpty());
        assertEquals("NONE", sink.list(10).get(0).queue());
        verify(tools, never()).translateLayout(anyString(), anyString());
        verify(tools, never()).redrawImage(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void illegalTextIsBlockedTaggedAndNeverTranslated() {
        LocalizationTools tools = mock(LocalizationTools.class);
        when(tools.analyzeLayout("im_0"))
                .thenReturn(layoutJson("全网最低价 第一", "SOLID", true));
        InMemoryReviewSink sink = new InMemoryReviewSink();

        PipelineResult r = run("", tools, sink);

        assertEquals(1, r.images().size());
        assertEquals(ImageStatus.BLOCKED, r.images().get(0).status());
        assertEquals("https://cdn.example.com/origin.png", r.images().get(0).url());
        assertEquals(TaskStatus.DONE_WITH_WARNINGS, r.status());
        assertFalse(r.complianceHits().isEmpty());
        assertEquals("AD_LAW", r.complianceHits().get(0).ruleId());
        assertEquals("RULE", r.complianceHits().get(0).source());
        assertEquals("compliance-v1", r.cost().get("complianceVersion"));
        assertTrue(((Number) r.cost().get("complianceHits")).intValue() >= 1);
        assertEquals("LEGAL", sink.list(10).get(0).queue());
        assertFalse(sink.list(10).get(0).complianceHits().isEmpty());
        verify(tools, never()).translateLayout(anyString(), anyString());
        verify(tools, never()).redrawImage(anyString(), anyString(), anyString(), anyString());
    }
}
