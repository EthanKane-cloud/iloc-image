package com.acme.iloc.model;

import java.util.List;

/**
 * 可插拔模型接口。
 *
 * 设计取舍：不让 LangChain4j 直接绑定厂商的多模态 API。各家在结构化输出、
 * 传图方式（base64 / URL / 文件 id）、图像编辑能力上差异极大，框架抽象盖不住；
 * LangChain4j 只负责 Agent / Tool / 记忆层，模型调用收敛到这个接口后面。
 * 换模型 = 换一个实现类，编排层零改动。
 */
public interface MultimodalClient {

    /** ① 版面分析 + 中文判定，返回严格 JSON（ImageLayout）。1 次/图，语言无关。 */
    String vision(byte[] image, String mimeType, String prompt);

    /** ② 纯文本结构化输出：翻译 / 节点决策。N 次/图·语种。 */
    String text(String prompt);

    /** ③ 新图回灌质检，返回严格 JSON（QcResult）。 */
    String qc(byte[] renderedImage, String mimeType, String lang, String prompt);

    /** ④ 可选兜底：复杂背景的生成式擦除（未配置时抛异常，编排层转 NEEDS_REVIEW）。 */
    default byte[] inpaint(byte[] image, List<double[]> bboxes1000, String hint) {
        throw new UnsupportedOperationException("inpaint provider not configured");
    }
}
