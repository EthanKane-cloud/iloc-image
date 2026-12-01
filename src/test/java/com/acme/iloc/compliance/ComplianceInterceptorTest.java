package com.acme.iloc.compliance;

import com.acme.iloc.model.Models.BgType;
import com.acme.iloc.model.Models.ComplianceHit;
import com.acme.iloc.model.Models.ImageLayout;
import com.acme.iloc.model.Models.TextBox;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ComplianceInterceptorTest {

    private static TextBox box(String id, String text, boolean compliance) {
        return new TextBox(id, new double[]{60, 70, 430, 150}, text, BgType.SOLID,
                "#000000", "LEFT", 40, true, compliance, 0.95, false);
    }

    private static ImageLayout layout(TextBox... boxes) {
        return new ImageLayout("im_0", true, 0.96, "test image", List.of(boxes));
    }

    private static ComplianceRuleSet rules() {
        return new ComplianceRuleSet("compliance-test-v1", List.of(
                new ComplianceRule("AD_LAW", "广告法绝对化用语", "BLOCK",
                        List.of("最好", "全网最低", "第一"), "",
                        "绝对化表述", "删除或改写", "广告法", true),
                new ComplianceRule("PLATFORM", "平台敏感", "REVIEW",
                        List.of("加微信"), "",
                        "站外引流", "运营判断", "平台规则", true)));
    }

    @Test
    void blocksIllegalTextAndTagsDetailsForOperations() {
        ComplianceInterceptor interceptor = new ComplianceInterceptor(true, false, rules());
        List<ComplianceHit> hits = interceptor.inspect("im_0", layout(box("b1", "全网最低价 第一", false)));

        assertFalse(hits.isEmpty());
        assertTrue(interceptor.isBlocked(hits));
        assertEquals("LEGAL", interceptor.queueOf(hits));
        ComplianceHit first = hits.get(0);
        assertEquals("im_0", first.imageId());
        assertEquals("b1", first.boxId());
        assertEquals("全网最低价 第一", first.text());
        assertEquals("AD_LAW", first.ruleId());
        assertEquals("BLOCK", first.action());
        assertEquals("RULE", first.source());
        assertEquals("compliance-test-v1", first.rulesVersion());
        assertNotNull(first.matchedTerm());
        assertNotNull(first.suggestion());
        assertNotNull(first.basis());
    }

    @Test
    void normalMarketingTextPasses() {
        ComplianceInterceptor interceptor = new ComplianceInterceptor(true, false, rules());
        assertTrue(interceptor.inspect("im_0", layout(
                box("b1", "限时直降", false), box("b2", "包邮", false))).isEmpty());
    }

    @Test
    void normalizesFullWidthSpacesAndCase() {
        ComplianceInterceptor interceptor = new ComplianceInterceptor(true, false, rules());
        List<ComplianceHit> hits = interceptor.inspect("im_0", layout(box("b1", "最 好", false)));
        assertEquals(1, hits.size());
        assertEquals("最好", hits.get(0).matchedTerm());
    }

    @Test
    void disabledModuleNeverBlocks() {
        ComplianceInterceptor interceptor = new ComplianceInterceptor(false, false, rules());
        assertTrue(interceptor.inspect("im_0", layout(box("b1", "全网最低", false))).isEmpty());
    }

    @Test
    void modelComplianceFlagIsOptIn() {
        assertEquals(0, new ComplianceInterceptor(true, false, rules())
                .inspect("im_0", layout(box("b1", "生产日期", true))).size());
        List<ComplianceHit> hits = new ComplianceInterceptor(true, true, rules())
                .inspect("im_0", layout(box("b1", "生产日期", true)));
        assertEquals(1, hits.size());
        assertEquals("MODEL", hits.get(0).source());
        assertEquals("REVIEW", hits.get(0).action());
        assertEquals("OPS", new ComplianceInterceptor(true, true, rules()).queueOf(hits));
    }

    @Test
    void reviewOnlyRulesGoToOpsQueue() {
        ComplianceInterceptor interceptor = new ComplianceInterceptor(true, false, rules());
        List<ComplianceHit> hits = interceptor.inspect("im_0", layout(box("b1", "加微信领券", false)));
        assertEquals(1, hits.size());
        assertEquals("PLATFORM", hits.get(0).ruleId());
        assertEquals("OPS", interceptor.queueOf(hits));
    }
}
