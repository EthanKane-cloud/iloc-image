package com.acme.iloc.compliance;

import java.util.List;

/** 规则清单文件（默认 classpath:compliance-rules.json）的顶层结构。 */
public record ComplianceRuleSet(String version, List<ComplianceRule> rules) {

    public static final String FALLBACK_VERSION = "compliance-v1";

    public ComplianceRuleSet {
        rules = rules == null ? List.of() : rules;
    }

    public String version() {
        return version == null || version.isBlank() ? FALLBACK_VERSION : version;
    }

    public long enabledCount() { return rules.stream().filter(ComplianceRule::isEnabled).count(); }
}
