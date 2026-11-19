package com.fantasysea.clanservice.signaling.dto

import com.fantasysea.clanservice.common.validation.requiredBoolean
import com.fantasysea.clanservice.common.validation.requiredText
import tools.jackson.databind.JsonNode

/**
 * CALL_* 呼叫信令的入站 payload 校验。
 *
 * callId 由服务端生成并放在帧的 requestId 上；这里额外校验 payload 中的同名字段，
 * 保证两端日志与 UI 都能用同一个关联 ID，且不接受客户端伪造的 callId 作为状态键。
 */
object CallPayloads {
    const val MAX_CALL_ID_BYTES = 64

    fun callId(payload: JsonNode): String = payload.requiredText("callId", MAX_CALL_ID_BYTES)

    fun muted(payload: JsonNode): Boolean = payload.requiredBoolean("muted")
}
