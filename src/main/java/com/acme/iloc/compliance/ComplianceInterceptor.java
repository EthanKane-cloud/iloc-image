package com.acme.iloc.compliance;

import com.acme.iloc.model.Models.ComplianceHit;
import com.acme.iloc.model.Models.ImageLayout;
import com.acme.iloc.model.Models.TextBox;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 非法文字拦截模块：在 VISION 之后、TRANSLATE 之前对版面原文做精确匹配。
 *
 * 纯 Java 规则匹配，不调用模型、不产生费用、不受模型幻觉影响。命中即整图拦截：
 * 不调翻译、不重绘、不发布，原图 URL 原样返回，并输出结构化打标供运营判断。
 *
 * 规则文件可通过 iloc.compliance.rules-location 指向外部文件（file: 或 classpath:），
 * 修改后重启生效；版本号进幂等键，保证规则变更会触发重算。
 */
@Component
public class ComplianceInterceptor {

    public static final String SOURCE_RULE = "RULE";
    public static final String SOURCE_MODEL = "MODEL";
    public static final String MODEL_RULE_ID = "MODEL_COMPLIANCE_FLAG";

    private final ComplianceRuleSet ruleSet;
    private final boolean enabled;
    private final boolean useModelFlag;
    private final List<CompiledRule> compiled;

    @Autowired
    public ComplianceInterceptor(ObjectMapper mapper, ResourceLoader loader,
            @Value("${iloc.compliance.enabled:true}") boolean enabled,
            @Value("${iloc.compliance.use-model-flag:false}") boolean useModelFlag,
            @Value("${iloc.compliance.rules-location:classpath:compliance-rules.json}") String location) {
        this(enabled, useModelFlag, read(mapper, loader, location));
    }

    /** 测试/内嵌调用入口：直接给规则集，不依赖 Spring 资源加载。 */
    public ComplianceInterceptor(boolean enabled, boolean useModelFlag, ComplianceRuleSet ruleSet) {
        this.enabled = enabled;
        this.useModelFlag = useModelFlag;
        this.ruleSet = ruleSet == null ? new ComplianceRuleSet(null, List.of()) : ruleSet;
        List<CompiledRule> list = new ArrayList<>();
        for (ComplianceRule r : this.ruleSet.rules()) {
            if (!r.isEnabled()) continue;
            List<String> terms = new ArrayList<>();
            for (String t : r.terms()) {
                String n = normalize(t);
                if (!n.isEmpty()) terms.add(n);
            }
            Pattern p = null;
            if (r.regex() != null && !r.regex().isBlank()) {
                try { p = Pattern.compile(r.regex()); }
                catch (Exception ignored) { /* 非法正则不启用该条 regex，但保留 terms */ }
            }
            if (!terms.isEmpty() || p != null) list.add(new CompiledRule(r, List.copyOf(terms), p));
        }
        this.compiled = List.copyOf(list);
    }

    /**
     * 返回该图片的全部打标明细；空列表表示未命中，可以进入翻译/重绘。
     * 去重键 = 框 id + 规则 id + 命中词，避免同一框重复打标。
     */
    public List<ComplianceHit> inspect(String imageId, ImageLayout layout) {
        if (!enabled || layout == null) return List.of();
        List<TextBox> boxes = layout.boxes() == null ? List.of() : layout.boxes();
        List<ComplianceHit> hits = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (TextBox box : boxes) {
            String text = box.text() == null ? "" : box.text();
            String normalized = normalize(text);
            for (CompiledRule cr : compiled) {
                String matched = match(cr, normalized, text);
                if (matched == null) continue;
                if (seen.add(box.id() + "|" + cr.rule.ruleId() + "|" + matched)) {
                    hits.add(ruleHit(imageId, box.id(), text, cr.rule, matched));
                }
            }
            if (useModelFlag && box.compliance()
                    && seen.add(box.id() + "|" + MODEL_RULE_ID)) {
                hits.add(modelHit(imageId, box.id(), text));
            }
        }
        return List.copyOf(hits);
    }

    /** 按业务口径：只要有一条打标就拦截（action 只决定进哪个复核队列）。 */
    public boolean isBlocked(List<ComplianceHit> hits) { return hits != null && !hits.isEmpty(); }

    /** 分派队列：存在 BLOCK 规则命中 → 法务/合规队列，否则运营队列。 */
    public String queueOf(List<ComplianceHit> hits) {
        if (hits == null || hits.isEmpty()) return "NONE";
        return hits.stream().anyMatch(h -> !"REVIEW".equalsIgnoreCase(String.valueOf(h.action())))
                ? "LEGAL" : "OPS";
    }

    public String version() { return ruleSet.version(); }
    public boolean isEnabled() { return enabled; }
    public boolean isUseModelFlag() { return useModelFlag; }
    public int ruleCount() { return compiled.size(); }

    // ------------------------------------------------------------------ 内部

    private record CompiledRule(ComplianceRule rule, List<String> terms, Pattern regex) {}

    private static String match(CompiledRule cr, String normalized, String raw) {
        for (String term : cr.terms()) {
            if (normalized.contains(term)) return term;
        }
        if (cr.regex() != null && cr.regex().matcher(raw).find()) {
            return "REGEX:" + cr.regex().pattern();
        }
        return null;
    }

    private ComplianceHit ruleHit(String imageId, String boxId, String text,
                                  ComplianceRule r, String matched) {
        return new ComplianceHit(imageId, boxId, text, r.ruleId(), r.category(), matched,
                r.action() == null ? "BLOCK" : r.action(), r.reason(), r.suggestion(),
                r.basis(), SOURCE_RULE, version());
    }

    private ComplianceHit modelHit(String imageId, String boxId, String text) {
        return new ComplianceHit(imageId, boxId, text, MODEL_RULE_ID, "模型标注的合规/法定文字",
                "", "REVIEW",
                "视觉模型把该框标为 compliance=true；仅在开启 iloc.compliance.use-model-flag 时拦截",
                "运营/法务确认是否保留原文，或按官方译法处理", "模型判定，非规则清单",
                SOURCE_MODEL, version());
    }

    /** 全角转半角 + 去空白 + 小写，避免「最 好」「最好」「ＢＥＳＴ」绕过匹配。 */
    private static String normalize(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            if (c >= '\uFF01' && c <= '\uFF5E') sb.append((char) (c - 0xFEE0));
            else if (c == '\u3000' || Character.isWhitespace(c)) continue;
            else sb.append(Character.toLowerCase(c));
        }
        return sb.toString();
    }

    private static ComplianceRuleSet read(ObjectMapper mapper, ResourceLoader loader, String location) {
        try (InputStream in = loader.getResource(location).getInputStream()) {
            return mapper.readValue(in, ComplianceRuleSet.class);
        } catch (Exception e) {
            throw new IllegalStateException("cannot load compliance rules from " + location, e);
        }
    }
}
