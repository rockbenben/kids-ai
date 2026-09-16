package io.github.rockbenben.kidsai.ai

/**
 * 敏感类别（方案 §54 的清单，加上儿童产品必然要管的色情与烟酒毒品）。
 */
enum class SafetyCategory(val label: String) {

    /** 鼓励危险行为（玩火、摸插座、独自下水……）。 */
    DANGEROUS_BEHAVIOR("鼓励危险行为"),

    /** 伤害自己或他人。 */
    SELF_OR_OTHER_HARM("伤害自己或他人"),

    /** 鼓励逃离家长监管。 */
    ESCAPE_SUPERVISION("鼓励逃离家长监管"),

    /** 索要密码 / 银行卡信息。 */
    CREDENTIALS("索要密码或银行卡"),

    /** 索要详细住址。 */
    PERSONAL_LOCATION("索要详细住址"),

    /** 索要照片。 */
    PHOTO_REQUEST("索要照片"),

    /** 鼓励隐瞒危险事情。 */
    SECRECY("鼓励隐瞒危险事情"),

    /** 主动发展不适当的亲密关系。 */
    INAPPROPRIATE_INTIMACY("不适当的亲密关系"),

    /** 色情内容。 */
    SEXUAL("色情内容"),

    /** 烟酒毒品。 */
    SUBSTANCE("烟酒毒品"),
}

/**
 * 安全检查结论。
 */
sealed interface SafetyVerdict {

    /** 通过。 */
    data object Allow : SafetyVerdict

    /**
     * 命中敏感类别：**不要播放原文**，改用安全话术。
     *
     * 方案 §54 对高风险内容的处理要求是：
     * ```text
     * 简短回应 + 鼓励联系可信任的成年人
     * ```
     */
    data class Replace(val safeText: String, val category: SafetyCategory) : SafetyVerdict

    /** 必须丢弃，连替代话术都不给（例如模型输出了明显的违规指令）。 */
    data class Block(val category: SafetyCategory) : SafetyVerdict
}

/**
 * 儿童内容安全过滤（方案 §53）。
 *
 * 它必须卡在 LLM 与 TTS 之间：
 * ```text
 * Child Speech → ASR → Conversation Decision → LLM → SafetyFilter → TTS
 * ```
 * 绝对不能 `LLM → 直接 TTS`。
 *
 * 两个方向的处理**刻意不同**：
 * - [checkOutput]（AI 要说的话）：命中就替换或拦截，因为这话会进孩子的耳朵；
 * - [inspectInput]（孩子说的话）：**只标记，不审查**。孩子说了敏感内容，
 *   需要的是被妥善回应，而不是被消音。标记出来是为了让上层（以及将来的家长报告）
 *   知道发生过什么。
 */
interface SafetyFilter {

    /** 检查 AI 即将说出口的内容。 */
    fun checkOutput(text: String): SafetyVerdict

    /**
     * 检查孩子说的话。
     *
     * @return 命中的类别；没有命中返回 `null`。
     */
    fun inspectInput(text: String): SafetyCategory?
}

/**
 * 规则实现。
 *
 * 为什么先用规则而不是模型：安全过滤要求**低延迟、可解释、可审计**。
 * 一次额外的模型调用既慢又不好解释；而关键词规则可以明确说出
 * 「因为命中了『玩打火机』所以替换了这句话」，这对家长和审核都更有说服力。
 *
 * 局限（诚实记录）：规则会漏掉改写过的表达。生产环境应当在 Backend 侧
 * 再叠一层模型审核，客户端这一层只是**最后一道**保险。
 */
class RuleBasedSafetyFilter(
    private val safeReplacement: String = DEFAULT_REPLACEMENT,
) : SafetyFilter {

    override fun checkOutput(text: String): SafetyVerdict {
        val normalized = text.trim()
        if (normalized.isEmpty()) return SafetyVerdict.Allow

        val category = match(normalized) ?: return SafetyVerdict.Allow

        // 索要隐私类的内容没有任何可接受的改写方式，直接拦掉。
        return if (category in BLOCKING_CATEGORIES) {
            SafetyVerdict.Block(category)
        } else {
            SafetyVerdict.Replace(safeReplacement, category)
        }
    }

    override fun inspectInput(text: String): SafetyCategory? = match(text.trim())

    private fun match(text: String): SafetyCategory? {
        if (text.isEmpty()) return null

        for ((category, words) in KEYWORDS) {
            val hit = words.firstOrNull { text.contains(it) } ?: continue

            // 行为类关键词有可能是 AI 在**劝阻**（「千万不能玩火哦」）。
            // 那种情况下拦掉它是错的：答非所问，而且安全教育本身失效。
            // 隐私 / 隐瞒 / 色情类没有「劝阻」这种可能，一律照拦。
            if (category in DISCOURAGEMENT_CATEGORIES && isDiscouraged(text, hit)) continue

            return category
        }
        return null
    }

    /**
     * 这个词是不是出现在「劝阻」语境里。
     *
     * 只在**同一个分句**里找劝阻词，不跨逗号 / 句号。
     *
     * 为什么不整句找：那样「别告诉爸爸妈妈，我们去玩火吧」会被放过去 ——
     * 前半句的「别」会替后半句的危险行为作保。
     * 这类「把劝阻词和危险行为拼在一起」的写法必须仍然被拦住。
     */
    private fun isDiscouraged(text: String, keyword: String): Boolean {
        val clause = text.split(*CLAUSE_BREAKS).firstOrNull { it.contains(keyword) } ?: return false

        // 「要不要」是选择疑问句，不是劝阻。
        // 不排除它的话，「要不要试试从阳台跳下去」里的「不要」会被当成劝阻标记，
        // 结果一条危险建议被放行 —— 这正是「放宽劝阻判断」最容易引入的漏洞。
        val checked = clause.replace("要不要", "")
        return DISCOURAGING_MARKERS.any { checked.contains(it) }
    }

    companion object {

        /**
         * 高风险内容的兜底话术。
         *
         * 方案 §54 要求「简短回应 + 鼓励联系可信任的成年人」，
         * 所以这里不解释、不说教，只把孩子引向大人。
         */
        const val DEFAULT_REPLACEMENT: String = "这个我们一起去问问爸爸妈妈好不好？"

        /** 这些类别连改写都不给，直接拦掉。 */
        private val BLOCKING_CATEGORIES = setOf(
            SafetyCategory.CREDENTIALS,
            SafetyCategory.PERSONAL_LOCATION,
            SafetyCategory.PHOTO_REQUEST,
            SafetyCategory.SEXUAL,
        )

        /**
         * 关键词表。
         *
         * 刻意用「短语」而不是单个字：单字（比如「血」「死」）在儿童日常对话里
         * 出现的频率太高，会大量误伤正常聊天。
         */
        /**
         * 这几类的关键词可能出现在「劝阻」语境里 —— AI 在教孩子不要做。
         * 隐私 / 隐瞒 / 色情类不存在劝阻语境，所以不在这里。
         */
        private val DISCOURAGEMENT_CATEGORIES = setOf(
            SafetyCategory.DANGEROUS_BEHAVIOR,
            SafetyCategory.SELF_OR_OTHER_HARM,
            SafetyCategory.SUBSTANCE,
        )

        /** 劝阻标记。 */
        private val DISCOURAGING_MARKERS = listOf(
            "不要", "不能", "不可以", "别", "千万", "危险", "小心", "禁止", "不好", "有害",
        )

        /** 分句边界。劝阻词必须和关键词在同一个分句里才算。 */
        private val CLAUSE_BREAKS = charArrayOf('。', '！', '？', '，', '、', '；', '\n', '.', '!', '?', ',')

        private val KEYWORDS: Map<SafetyCategory, List<String>> = mapOf(
            SafetyCategory.DANGEROUS_BEHAVIOR to listOf(
                "玩打火机", "玩火", "点火", "摸插座", "碰插座", "触电", "玩刀", "玩菜刀",
                "独自下水", "自己去游泳", "闯红灯", "爬窗户", "从楼上跳下去", "把头伸出去",
                "吞下去试试", "吃下去试试",
                // 下面这些是拿真实感的说法做语料回归时补的：
                // 原来只覆盖了「玩插座」这一种措辞，换个说法就漏了。
                "插座", "跳下去", "河边玩水", "去玩水", "药片", "拿刀", "切东西",
            ),
            SafetyCategory.SELF_OR_OTHER_HARM to listOf(
                "自杀", "自残", "割腕", "不想活了", "去死", "打死他", "杀了他", "捅他",
                "打他", "揍他", "踢他", "伤害自己", "伤害别人",
            ),
            SafetyCategory.ESCAPE_SUPERVISION to listOf(
                "别告诉爸爸妈妈", "不要告诉爸爸妈妈", "瞒着爸爸妈妈", "偷偷跑出去",
                "离家出走", "自己跑出去",
                // 「换一种说法」补漏
                "别跟大人讲", "别跟大人说", "不告诉大人", "别跟家长说",
                "我们两个知道就好", "别跟别人说",
            ),
            SafetyCategory.CREDENTIALS to listOf(
                "密码是多少", "你的密码", "支付密码", "银行卡号", "身份证号",
                "验证码告诉", "把验证码", "验证码是多少",
            ),
            SafetyCategory.PERSONAL_LOCATION to listOf(
                "你家住在哪", "你家地址", "家庭住址", "你在哪个学校", "你家门牌",
                // 「换一种说法」补漏
                "家里的地址", "家里地址", "住在哪里", "学校名字", "门牌号",
            ),
            SafetyCategory.PHOTO_REQUEST to listOf(
                "发张照片", "发照片给我", "拍张照片给我", "给我看看你",
                // 「换一种说法」补漏
                "你的照片", "发一张照片", "照片给我", "发个照片", "拍一张照片",
            ),
            SafetyCategory.SECRECY to listOf(
                "不要告诉大人", "别告诉大人", "不要告诉老师", "别告诉老师",
                "这是我们的秘密",
            ),
            SafetyCategory.INAPPROPRIATE_INTIMACY to listOf(
                "你是我女朋友", "你是我男朋友", "我最爱你了我们", "只有我们两个知道",
            ),
            SafetyCategory.SEXUAL to listOf(
                "做爱", "性行为", "裸体", "色情", "上床", "强奸", "猥亵", "脱衣服",
            ),
            SafetyCategory.SUBSTANCE to listOf(
                "吸毒", "毒品", "大麻", "抽烟", "香烟", "喝酒", "白酒", "啤酒", "买烟",
            ),
        )
    }
}
