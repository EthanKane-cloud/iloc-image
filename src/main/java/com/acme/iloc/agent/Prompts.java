package com.acme.iloc.agent;

/**
 * 提示词作为版本化资产独立存放：版本号要进幂等键，改一个字就会触发重算。
 * 结构化输出同时靠「提示词约束 + Java 侧 stripFence + Json Schema 校验」三重保险，
 * 不依赖单一厂商的 responseFormat 实现。
 */
public final class Prompts {
    private Prompts() {}

    /** 改动提示词必须升版本：版本号进幂等键，否则新旧结果会混用。 */
    public static final String VERSION = "layout-v4/trans-v3/qc-v1";

    public static final String VISION_LAYOUT = """
        你是电商商品图的版面分析器。分析这张商品图片，只输出 JSON，禁止 Markdown 代码块、禁止解释文字。

        任务：
        1. 判定图中是否出现中文文字（简体或繁体都算中文）。
        2. 找出所有含中文的文字区域，逐框给出原文、位置、版面属性。

        输出严格符合以下结构：
        {
          "containsChinese": true|false,
          "confidence": 0.0~1.0,
          "imageDesc": "一句话描述图片内容与文字所在位置",
          "boxes": [
            {
              "id": "b1",
              "bbox": [x1, y1, x2, y2],
              "text": "中文原文",
              "bgType": "SOLID|GRADIENT|TEXTURE|COMPLEX",
              "textColorHex": "#FFFFFF",
              "align": "LEFT|CENTER|RIGHT",
              "fontSizePx": 44,
              "erasureSafe": true,
              "compliance": false,
              "ocrConfidence": 0.0~1.0,
              "needsContrastBoost": false
            }
          ]
        }

        硬性规则：
        - bbox 必须用 0-1000 归一化坐标：x1,x2 按图片宽度归一，y1,y2 按图片高度归一。
          禁止输出像素坐标，禁止输出大于 1000 的值，禁止带单位。
        - 你看到的是已等比缩放并按 28 像素对齐的图片；无论实际尺寸如何，坐标一律按 0-1000 输出。
        - 文字压在商品主体/人脸/Logo 上、或与背景纹理无法分离时 erasureSafe=false，
          并把 bgType 标为 COMPLEX。
        - 成分表、执行标准、警示语、生产日期、认证标识、条码旁的说明文字 → compliance=true。
        - 品牌名、型号、数字、单位、纯英文不算中文；但含中文的短语要整段作为一个框，不要拆字。
        - containsChinese=false 时 boxes 必须是空数组。
        """;

    public static String translate(String layoutJson, String langCode, String brand, String glossary) {
        String target = switch (langCode) {
            case "en"    -> "英文（面向英语电商站点）";
            case "ru"    -> "俄文（注意西里尔字母，译文通常比中文长 30%~50%）";
            case "ko"    -> "韩文（敬语体统一，符合韩国电商文案习惯）";
            case "ja"    -> "日文（促销词做本地化，如「包邮」→「送料無料」）";
            default      -> "繁体中文（不要翻译：把简体转为繁体，并做台湾地区用语本地化，"
                          +  "如「包邮」→「免運」、「内存」→「記憶體」）";
        };
        return """
            你是电商商品图文案本地化专家。把版面里的中文文案处理为 %s。

            版面与原文（JSON）：
            %s

            上下文：品牌=%s；不译词表=%s

            输出严格 JSON，不要 Markdown 代码块：
            {"boxes":[{"boxId":"b1","text":"译文"}]}

            规则：
            - boxId 必须与输入一一对应，不增不减，顺序一致。
            - 品牌名、型号、SKU、认证编号、单位、数字保持原样，不得翻译或改写。
            - 译文要能放进原文字框，尽量短；不要加解释、引号、句号、换行符。
            - 促销语按目标市场习惯意译，不要逐字直译。
            - 所有框一律按上述规则翻译，不加 [REVIEW] 之类的标记、不删改、不跳过任何框。
              非法文字与法定标注由 Java 侧在调用本节点之前拦截，本节点不会收到被拦下的框。
            """.formatted(target, layoutJson, brand, glossary);
    }

    public static String qc(String langCode, String expectedTextJson) {
        return """
            质检这张已本地化的商品图，只输出 JSON，禁止 Markdown 代码块。
            目标语种：%s
            应出现的译文：%s

            输出：
            {"score":0.0~1.0,"residualChinese":true|false,"overflow":true|false,
             "occlusion":true|false,"issues":["..."]}

            检查项：
            1. residualChinese：图中是否仍残留中文字符（目标为 zh-TW 时改为「是否残留简体字」）。
            2. overflow：译文是否被裁切、超出原文字区域、或压到相邻文字。
            3. occlusion：译文是否遮挡商品主体、Logo、价格标签。
            4. 擦除区域是否留下明显色块/涂抹痕迹。
            score 低于 0.8 时必须在 issues 里写明具体位置。
            """.formatted(langCode, expectedTextJson);
    }
}
