package io.github.rockbenben.kidsai.data.settings

/**
 * 儿童年龄分组（方案 §52）。
 *
 * 年龄只影响四件事：语言复杂度、回复长度、等待时间、提问方式。
 * 不要用它做任何其它业务分支。
 */
enum class ChildAgeGroup(
    val label: String,
    val promptHint: String,
) {
    AGE_3_5("3-5 岁", "3-5 岁：用很短的句子和简单词语，多给情绪反馈，少问复杂问题。"),
    AGE_6_8("6-8 岁", "6-8 岁：句子简短、口语化，可以问简单的为什么。"),
    AGE_9_12("9-12 岁", "9-12 岁：可以进行更复杂的解释，但仍然要简短。"),
    AGE_13_PLUS("13 岁以上", "13 岁以上：可以像正常聊天一样交流，不要用哄小孩的语气。"),
}
