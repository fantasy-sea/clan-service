package com.fantasysea.clanservice.websocket

import com.fantasysea.clanservice.call.service.CallService
import com.fantasysea.clanservice.common.exception.BusinessException
import com.fantasysea.clanservice.common.exception.ErrorCode
import com.fantasysea.clanservice.control.service.ControlService
import com.fantasysea.clanservice.session.service.SessionService
import com.fantasysea.clanservice.signaling.service.SignalingService
import java.time.Clock
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode

/**
 * P4 WebSocket 消息路由：只做 type 分发、公共 ID 校验和 ERROR 映射，
 * 会话状态/权限/转发规则分别在 SessionService、ControlService、SignalingService。
 *
 * 返回值只用于“回给当前连接”的错误；成功转发由各 Service 直接投递对端。
 */
@Component
class WsMessageRouter(
    private val sessions: SessionService,
    private val signaling: SignalingService,
    private val control: ControlService,
    private val calls: CallService,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(WsMessageRouter::class.java)

    fun route(
        deviceId: String,
        type: String,
        requestId: String?,
        sessionId: String?,
        payload: JsonNode,
    ): WsOutboundMessage? {
        // 未知 type 是传输层错误，不要求 sessionId；保持既有 UNSUPPORTED_MESSAGE 语义。
        // 白名单与 when 分发同源于 ClientMessageType，杜绝两处清单漂移（新增类型只改一处）。
        val inbound = ClientMessageType.from(type)
            ?: return errorMessage("UNSUPPORTED_MESSAGE", "Unsupported message type", requestId, sessionId)
        return try {
            val sid = requireSessionId(sessionId)
            requireValidRequestId(requestId)
            when (inbound) {
                ClientMessageType.SESSION_CONNECTED -> sessions.connect(deviceId, sid)
                ClientMessageType.WEBRTC_OFFER -> signaling.offer(deviceId, requestId, sid, payload)
                ClientMessageType.WEBRTC_ANSWER -> signaling.answer(deviceId, requestId, sid, payload)
                ClientMessageType.ICE_CANDIDATE -> signaling.iceCandidate(deviceId, requestId, sid, payload)
                ClientMessageType.PERMISSION_STATUS -> control.permissionStatus(deviceId, sid, payload)
                ClientMessageType.CONTROL -> control.control(deviceId, requireRequestId(requestId), sid, payload)
                ClientMessageType.CONTROL_RESULT -> control.controlResult(deviceId, requireRequestId(requestId), sid, payload)
                ClientMessageType.CALL_REQUEST -> calls.request(deviceId, sid, payload)
                ClientMessageType.CALL_ACCEPT -> calls.accept(deviceId, sid, requireRequestId(requestId), payload)
                ClientMessageType.CALL_REJECT -> calls.reject(deviceId, sid, requireRequestId(requestId), payload)
                ClientMessageType.CALL_CANCEL -> calls.cancel(deviceId, sid, requireRequestId(requestId), payload)
                ClientMessageType.CALL_END -> calls.end(deviceId, sid, requireRequestId(requestId), payload)
                ClientMessageType.CALL_MUTE -> calls.mute(deviceId, sid, requireRequestId(requestId), payload)
                ClientMessageType.SIGNAL_ACK -> signaling.ack(requireRequestId(requestId))
            }
            when (inbound) {
                ClientMessageType.CALL_END,
                ClientMessageType.CALL_REJECT,
                ClientMessageType.CALL_CANCEL,
                -> signaling.clearSessionSignals(sid)

                else -> Unit
            }
            null
        } catch (ex: BusinessException) {
            errorMessage(
                code = ex.errorCode.name,
                message = ex.message ?: ex.errorCode.defaultMessage,
                requestId = requestId,
                sessionId = sessionId,
                retryAfterSeconds = ex.retryAfterSeconds,
            )
        } catch (ex: Exception) {
            // 只记录类型/设备/会话和堆栈；异常里的业务文案可能包含客户端输入，绝不回传。
            log.error("Realtime message failed: type={} deviceId={} sessionId={}", type, deviceId, sessionId, ex)
            errorMessage(ErrorCode.INTERNAL_ERROR.name, ErrorCode.INTERNAL_ERROR.defaultMessage, requestId, sessionId)
        }
    }

    /** 认证成功后由处理器调用，补发断连窗口内的未确认信令。 */
    fun replaySignalsForDevice(deviceId: String) = signaling.replayForDevice(deviceId)

    private fun requireSessionId(sessionId: String?): String {
        if (sessionId.isNullOrBlank() || sessionId.length > MAX_SESSION_ID_LENGTH) {
            throw BusinessException(ErrorCode.INVALID_PARAMETER, "Invalid sessionId")
        }
        return sessionId
    }

    private fun requireValidRequestId(requestId: String?) {
        if (requestId != null && (requestId.isBlank() || requestId.length > MAX_REQUEST_ID_LENGTH)) {
            throw BusinessException(ErrorCode.INVALID_PARAMETER, "Invalid requestId")
        }
    }

    private fun requireRequestId(requestId: String?): String = requestId
        ?: throw BusinessException(ErrorCode.INVALID_PARAMETER, "Invalid requestId")

    private fun errorMessage(
        code: String,
        message: String,
        requestId: String?,
        sessionId: String?,
        retryAfterSeconds: Long? = null,
    ): WsOutboundMessage {
        val payload = buildMap<String, Any> {
            put("code", code)
            put("message", message)
            if (retryAfterSeconds != null) put("retryAfter", retryAfterSeconds)
        }
        // 超长 ID 本身可能接近整帧上限，错误帧只回带合法范围内的关联 ID。
        return WsOutboundMessage(
            type = "ERROR",
            requestId = requestId?.takeIf { it.length <= MAX_REQUEST_ID_LENGTH },
            sessionId = sessionId?.takeIf { it.length <= MAX_SESSION_ID_LENGTH },
            timestamp = clock.millis(),
            payload = payload,
        )
    }

    companion object {
        const val MAX_SESSION_ID_LENGTH = 64
        const val MAX_REQUEST_ID_LENGTH = 128
    }
}

/**
 * 客户端入站消息类型的单一数据源。
 *
 * 白名单校验与 when 分发都基于本枚举：新增类型只需在此加一个条目，
 * Kotlin 的 when 穷尽性检查会在编译期强制补齐分发分支，从根源上避免
 * 「白名单有但分发缺失」或「分发有但白名单缺失」的协议漂移。
 *
 * 出站专用类型（CALL_RINGING / CALL_TIMEOUT / AUTH / PING 等）不属于客户端入站，
 * 故意不在此列。
 */
enum class ClientMessageType(val wire: String) {
    SESSION_CONNECTED("SESSION_CONNECTED"),
    WEBRTC_OFFER("WEBRTC_OFFER"),
    WEBRTC_ANSWER("WEBRTC_ANSWER"),
    ICE_CANDIDATE("ICE_CANDIDATE"),
    PERMISSION_STATUS("PERMISSION_STATUS"),
    CONTROL("CONTROL"),
    CONTROL_RESULT("CONTROL_RESULT"),
    CALL_REQUEST("CALL_REQUEST"),
    CALL_ACCEPT("CALL_ACCEPT"),
    CALL_REJECT("CALL_REJECT"),
    CALL_CANCEL("CALL_CANCEL"),
    CALL_END("CALL_END"),
    CALL_MUTE("CALL_MUTE"),
    SIGNAL_ACK("SIGNAL_ACK");

    companion object {
        private val byWire = entries.associateBy { it.wire }

        fun from(wire: String): ClientMessageType? = byWire[wire]

        /** 供协议一致性测试断言使用。 */
        val supportedWireTypes: Set<String> = byWire.keys
    }
}
