package com.acme.iloc.agent;

import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;

/**
 * LangChain4j 的「节点内决策器」。
 *
 * 刻意不做成能自由循环的 ReAct Agent：生产链路的先后顺序、并行度、重试、幂等
 * 全部由 ImageLocalizationOrchestrator 硬编码。LLM 只在「置信度不够 / 质检不过 /
 * 工具报错」这些边界上决定 PROCEED / RETRY / NEEDS_REVIEW / SKIP。
 *
 * 只挂载只读工具（见 LocalizationTools.ReadOnlyTools），禁止 LLM 自主触发
 * 翻译与重绘这类有计费、有副作用的动作。
 *
 * 版本适配：0.3x 用 dev.langchain4j.service.V；
 * 若 BOM 里没有 @V，改为 @UserMessage("{{it}}") + 单个 String 入参即可。
 * Spring Boot starter 用户可用 @AiService(tools = "readOnlyTools") 代替 AgentConfig 里的 builder。
 */
public interface LocalizationAgent {

    @SystemMessage("""
        你是国际商品图片本地化链路的节点决策器，不是执行器。
        外层状态机已经决定了流程顺序，你只判断「当前这一步的结果能不能放行」。

        可用只读工具：analyzeLayout（读版面）、qcImage（读质检）。
        禁止调用任何写操作工具；禁止自行发起翻译或重绘；禁止输出解释性长文。

        只输出如下 JSON：
        {"decision":"PROCEED|RETRY|NEEDS_REVIEW|SKIP","reason":"20字以内"}

        判定口径：
        - containsChinese=false 且 confidence>=0.85 → SKIP
        - confidence 在 0.60~0.85 之间 → RETRY（换更严的提示词重试一次）
        - confidence<0.60、含合规文字、背景不可擦除 → NEEDS_REVIEW
        - 质检 score>=0.8 且无残留中文/溢出/遮挡 → PROCEED
        - 质检失败且是首次 → RETRY；已是重试 → NEEDS_REVIEW
        """)
    @UserMessage("""
        阶段={{stage}}
        imageId={{imageId}}
        lang={{lang}}
        attempt={{attempt}}
        上游结果={{toolResult}}
        """)
    String decide(@V("stage") String stage,
                  @V("imageId") String imageId,
                  @V("lang") String lang,
                  @V("attempt") String attempt,
                  @V("toolResult") String toolResult);
}
