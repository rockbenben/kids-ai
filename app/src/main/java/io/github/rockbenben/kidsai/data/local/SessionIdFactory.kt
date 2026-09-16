package io.github.rockbenben.kidsai.data.local

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/**
 * 会话 ID 生成（方案 §41）。
 *
 * 格式：
 * ```text
 * session_20260916_a1b2c3d4
 * ```
 * 只包含日期与随机串，**不包含**设备标识、账号、儿童信息，
 * 避免会话 ID 本身变成隐私泄露渠道（方案 §55）。
 *
 * 使用 java.time（minSdk 26 起原生可用），`DateTimeFormatter` 本身线程安全，
 * 不需要 ThreadLocal 包装。
 */
object SessionIdFactory {

    private const val PREFIX = "session"

    private val formatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd", Locale.US)

    fun create(now: Long = System.currentTimeMillis()): String {
        val date = Instant.ofEpochMilli(now)
            .atZone(ZoneId.systemDefault())
            .toLocalDate()
            .format(formatter)
        val random = UUID.randomUUID().toString().replace("-", "").take(8)
        return "${PREFIX}_${date}_$random"
    }
}
