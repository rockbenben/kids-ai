package io.github.rockbenben.kidsai.classifier

/**
 * 把 ASR 文本归一化成「可以比较的形式」：去掉空白与常见标点。
 *
 * ## 为什么要单独抽出来
 *
 * 原来这段逻辑是 [RuleBasedSpeechClassifier] 的私有方法。2026-09-18 加
 * [io.github.rockbenben.kidsai.conversation.BargeInJudge] 时，它需要**同一件事** ——
 * 判断孩子插话时说的是不是一句填充词，而 ASR 会把一次「嗯」写成
 * 「嗯。」「嗯，」「嗯 嗯」。
 *
 * 于是有两个选择：抄一份，或者抽出来共用。抄一份的代价是**两份词表会飘**：
 * 分类器那边加了新标点、这边没加，同一个「嗯、」在两条路上得到不同结论 ——
 * 而这类分歧不报错，只是行为偶尔不一致。
 *
 * ## 判据是「去掉」而不是「替换成空格」
 *
 * 中文 ASR 的标点自带语气信息，但对「整串相等」这种判据来说它是噪声。
 * 直接删掉让「咳、咳」「咳 咳」「咳咳」三者等价 —— 这正是分类器需要的。
 */
internal object SpeechTextNormalizer {

    /**
     * 去掉空白与标点。
     *
     * ⚠️ 归一化**只做这一件事**，不转小写、不做同义词替换：
     * 两个调用方的判据都是「整串相等」，多做的每一步都是它们各自
     * 没要求过的行为，会让「为什么这个词没被认出来」变得难查。
     */
    fun normalize(text: String): String =
        text.filterNot { it.isWhitespace() || it in PUNCTUATION }

    private val PUNCTUATION = setOf(
        '。', '，', '、', '！', '？', '…', '·', '~', '～',
        '.', ',', '!', '?', '"', '\'', '“', '”', '‘', '’',
        '(', ')', '（', '）', '：', ':', '；', ';',
    )
}
