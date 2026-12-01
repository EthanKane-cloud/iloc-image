package com.acme.iloc.demo;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 验证案例的场景开关。一个开关覆盖状态机里最值得验的四条分支，
 * 不改动任何生产代码，只影响 ScriptedChatModel 返回的「模型结果」。
 */
public enum DemoScenario {

    OK("含中文 → 5 语种译文 → 5 张新图，全部 REDRAWN / DONE",
       "out/ 下出现 5 张 PNG；modelCalls.visionCalls=1、textCalls=4、qcCalls=5"),

    SKIP("动作① 判定无中文 → SKIPPED，零翻译零重绘",
         "result.status=DONE，唯一结果 status=SKIPPED；textCalls=0、qcCalls=0、0 张成品图"),

    QC_FAIL("质检不合格 → Agent 决策 RETRY → 二次仍失败 → NEEDS_REVIEW",
            "warnings 含 'QC failed'；decisionCalls=2×语种数；成品图已生成但被打回人工"),

    COMPLEX("版面含合规文字 → GATE 强制拦截 → NEEDS_REVIEW",
            "0 张成品图、0 次翻译；result.status=DONE_WITH_WARNINGS");

    public final String expect;
    public final String verify;

    DemoScenario(String expect, String verify) {
        this.expect = expect;
        this.verify = verify;
    }

    public static DemoScenario parse(String s) {
        if (s == null || s.isBlank()) return OK;
        String n = s.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        return Arrays.stream(values())
                .filter(v -> v.name().equals(n))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("unknown scenario: " + s));
    }

    public static List<String> names() {
        return Arrays.stream(values()).map(v -> v.name().toLowerCase(Locale.ROOT)).toList();
    }
}
