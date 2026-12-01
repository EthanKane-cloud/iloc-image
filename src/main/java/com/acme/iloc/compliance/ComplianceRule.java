package com.acme.iloc.compliance;

import java.util.List;

/**
 * 非法/受限文字规则。规则清单外置为 JSON，法务或运营补充词表不需要改代码、不需要重新编译，
 * 但改完必须同步升 ComplianceRuleSet.version —— 版本号进幂等键，否则旧结果不会重算。
 *
 * action 只影响复核队列分派（BLOCK → 法务/合规队列，REVIEW → 运营队列）；
 * 按当前业务口径，只要命中就拦截：不翻译、不重绘、不自动出图。
 */
public record ComplianceRule(
        String ruleId,
        String category,
        String action,
        List<String> terms,
        String regex,
        String reason,
        String suggestion,
        String basis,
        Boolean enabled) {

    public ComplianceRule {
        terms = terms == null ? List.of() : terms;
    }

    /** JSON 里省略 enabled 时默认启用，避免新增规则因漏字段而静默失效。 */
    public boolean isEnabled() { return enabled == null || enabled; }

    public boolean isBlockAction() { return !"REVIEW".equalsIgnoreCase(String.valueOf(action)); }
}
