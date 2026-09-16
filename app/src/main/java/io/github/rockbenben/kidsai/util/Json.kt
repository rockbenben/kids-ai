package io.github.rockbenben.kidsai.util

import kotlinx.serialization.json.Json

/**
 * 全局 JSON 配置（方案 §39：WebSocket 消息统一使用 JSON）。
 *
 * 采用宽松解析策略：后端新增字段时，旧版客户端不应直接崩溃。
 */
object AppJson {

    val instance: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        isLenient = false
    }
}
