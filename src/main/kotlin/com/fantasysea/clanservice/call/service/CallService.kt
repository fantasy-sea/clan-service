package com.fantasysea.clanservice.call.service

import com.fantasysea.clanservice.common.cleanup.SessionTerminatedEvent
import com.fantasysea.clanservice.common.exception.BusinessException
import com.fantasysea.clanservice.common.exception.ErrorCode
import com.fantasysea.clanservice.common.ratelimit.InMemoryRateLimiter
import com.fantasysea.clanservice.common.util.UlidGenerator
import com.fantasysea.clanservice.device.repository.DeviceRepository
import com.fantasysea.clanservice.session.entity.RemoteSessionStatus
import com.fantasysea.clanservice.session.service.SessionService
import com.fantasysea.clanservice.signaling.dto.CallPayloads
import com.fantasysea.clanservice.websocket.WsEventGateway
import com.fantasysea.clanservice.websocket.WsOutboundMessage
import java.time.Clock
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledFuture
import org.springframework.context.event.EventListener
import org.springframework.scheduling.TaskScheduler
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode

/**
 * 语音通话的呼叫控制：只转发信令、不接触媒体。
 *
 * 音频作为 WebRTC 既有 PeerConnection 的新 m-line 加入，SDP/ICE 仍走
 * WEBRTC_OFFER / WEBRTC_ANSWER / ICE_CANDIDATE，本服务只管 CALL_* 生命周期。
 *
 * 线程模型：状态写在 [lock] 内；所有投递通过 [gateway] 完成，定时器回调在调度线程。
 */
@Service
class CallService(
    private val sessions: SessionService,
    private val devices: DeviceRepository,
    private val gateway: WsEventGateway,
    private val rateLimiter: InMemoryRateLimiter,
    private val scheduler: TaskScheduler,
    private val ulidGenerator: UlidGenerator,
    private val clock: Clock,
) {
    private enum class Phase { RINGING, ACTIVE }

    private data class CallState(
        val callId: String,
        val sessionId: String,
        val callerId: String,
        val calleeId: String,
        var phase: Phase,
        var timeout: ScheduledFuture<*>?,
    )

    private val lock = Any()
    private val bySession = ConcurrentHashMap<String, CallState>()
    private val byCallId = ConcurrentHashMap<String, CallState>()

    fun request(deviceId: String, sessionId: String, payload: JsonNode) {
        rateLimiter.check(NAMESPACE, deviceId, LIMIT, WINDOW)
        val relay = sessions.requireRelay(deviceId, sessionId, CONNECTED_ONLY)
        val peerId = relay.peerOf(deviceId)
        if (!gateway.isReachable(peerId)) throw BusinessException(ErrorCode.DEVICE_OFFLINE)

        synchronized(lock) {
            if (bySession.containsKey(sessionId)) throw BusinessException(ErrorCode.CALL_BUSY)
        }

        val callId = "call_${ulidGenerator.ulid()}"
        val expiresAt = clock.instant().plus(RING_TTL)
        val state = CallState(callId, sessionId, deviceId, peerId, Phase.RINGING, null)
        synchronized(lock) {
            // 双重检查：并发请求时只有一个调用方能进入 RINGING。
            if (bySession.containsKey(sessionId)) throw BusinessException(ErrorCode.CALL_BUSY)
            bySession[sessionId] = state
            byCallId[callId] = state
        }
        state.timeout = scheduler.schedule({ onRingTimeout(callId) }, expiresAt)

        val caller = devices.findById(deviceId).orElse(null)
        val summary = mutableMapOf<String, Any?>(
            "deviceId" to deviceId,
            "deviceName" to (caller?.deviceName ?: "对方设备"),
            "platform" to (caller?.platform?.name ?: "ANDROID"),
        )
        caller?.model?.let { summary["model"] = it }
        caller?.androidVersion?.let { summary["androidVersion"] = it }
        // 主叫方也需要拿到服务端分配的 callId，才能取消/静音/关联超时事件。
        send(deviceId, "CALL_RINGING", state, mapOf("expiresAt" to expiresAt))
        send(peerId, "CALL_REQUEST", state, mapOf("caller" to summary, "expiresAt" to expiresAt))
    }

    fun accept(deviceId: String, sessionId: String, callId: String, payload: JsonNode) {
        checkCallId(payload, callId)
        val state = requireCall(callId, sessionId, deviceId, expectCaller = false)
        synchronized(lock) {
            if (state.phase != Phase.RINGING) throw BusinessException(ErrorCode.CALL_NOT_IN_PROGRESS)
            state.phase = Phase.ACTIVE
            state.timeout?.cancel(false)
            state.timeout = null
        }
        send(state.callerId, "CALL_ACCEPT", state, emptyMap())
    }

    fun reject(deviceId: String, sessionId: String, callId: String, payload: JsonNode) {
        checkCallId(payload, callId)
        val state = requireCall(callId, sessionId, deviceId, expectCaller = false)
        val reason = payload.path("reason").asText(null)?.takeIf { it.isNotBlank() }?.take(64)
        finish(state)
        send(state.callerId, "CALL_REJECT", state, mapOf("reason" to reason))
    }

    fun cancel(deviceId: String, sessionId: String, callId: String, payload: JsonNode) {
        checkCallId(payload, callId)
        val state = requireCall(callId, sessionId, deviceId, expectCaller = true)
        finish(state)
        send(state.calleeId, "CALL_CANCEL", state, mapOf("reason" to "CANCELLED"))
    }

    fun end(deviceId: String, sessionId: String, callId: String, payload: JsonNode) {
        checkCallId(payload, callId)
        val state = requireCall(callId, sessionId, deviceId, expectCaller = null)
        finish(state)
        send(peerOf(state, deviceId), "CALL_END", state, mapOf("reason" to "ENDED"))
    }

    fun mute(deviceId: String, sessionId: String, callId: String, payload: JsonNode) {
        checkCallId(payload, callId)
        val state = requireCall(callId, sessionId, deviceId, expectCaller = null)
        if (state.phase != Phase.ACTIVE) throw BusinessException(ErrorCode.CALL_NOT_IN_PROGRESS)
        val muted = CallPayloads.muted(payload)
        send(peerOf(state, deviceId), "CALL_MUTE", state, mapOf("muted" to muted))
    }

    /** 会话结束/失败时清理通话，并通知对端，避免残留 RINGING/ACTIVE 状态。 */
    @EventListener
    fun onSessionTerminated(event: SessionTerminatedEvent) {
        val state = synchronized(lock) { bySession.remove(event.sessionId) } ?: return
        synchronized(lock) {
            byCallId.remove(state.callId, state)
            state.timeout?.cancel(false)
            state.timeout = null
        }
        sendQuietly(state.calleeId, "CALL_END", state, mapOf("reason" to event.reason))
        sendQuietly(state.callerId, "CALL_END", state, mapOf("reason" to event.reason))
    }

    private fun onRingTimeout(callId: String) {
        val state = synchronized(lock) {
            val current = byCallId[callId] ?: return@synchronized null
            if (current.phase != Phase.RINGING) return@synchronized null
            bySession.remove(current.sessionId, current)
            byCallId.remove(callId, current)
            current.timeout?.cancel(false)
            current.timeout = null
            current
        } ?: return
        sendQuietly(state.callerId, "CALL_TIMEOUT", state, mapOf("reason" to "RING_TIMEOUT"))
        sendQuietly(state.calleeId, "CALL_CANCEL", state, mapOf("reason" to "RING_TIMEOUT"))
    }

    private fun finish(state: CallState) {
        synchronized(lock) {
            bySession.remove(state.sessionId, state)
            byCallId.remove(state.callId, state)
            state.timeout?.cancel(false)
            state.timeout = null
        }
    }

    private fun requireCall(
        callId: String,
        sessionId: String,
        deviceId: String,
        expectCaller: Boolean?,
    ): CallState {
        val state = byCallId[callId] ?: throw BusinessException(ErrorCode.CALL_NOT_IN_PROGRESS)
        if (state.sessionId != sessionId) throw BusinessException(ErrorCode.CALL_NOT_IN_PROGRESS)
        if (deviceId != state.callerId && deviceId != state.calleeId) {
            throw BusinessException(ErrorCode.CALL_NOT_ALLOWED)
        }
        if (expectCaller != null && (deviceId == state.callerId) != expectCaller) {
            throw BusinessException(ErrorCode.CALL_NOT_ALLOWED)
        }
        // 再确认会话仍在 CONNECTED，避免 DB 状态已变但内存态未清理的窗口。
        sessions.requireRelay(deviceId, sessionId, CONNECTED_ONLY)
        return state
    }

    private fun peerOf(state: CallState, deviceId: String): String =
        if (deviceId == state.callerId) state.calleeId else state.callerId

    private fun checkCallId(payload: JsonNode, callId: String) {
        // payload.callId 仅作客户端自检；状态键以帧的 requestId 为准。
        if (payload.hasNonNull("callId") && payload.path("callId").asText() != callId) {
            throw BusinessException(ErrorCode.CALL_NOT_IN_PROGRESS)
        }
    }

    private fun send(target: String, type: String, state: CallState, extra: Map<String, Any?>) {
        val payload = extra.toMutableMap()
        payload["callId"] = state.callId
        val delivered = gateway.send(
            target,
            WsOutboundMessage(
                type = type,
                requestId = state.callId,
                sessionId = state.sessionId,
                timestamp = clock.millis(),
                payload = payload,
            ),
        )
        if (!delivered) throw BusinessException(ErrorCode.DEVICE_OFFLINE)
    }

    private fun sendQuietly(target: String, type: String, state: CallState, extra: Map<String, Any?>) {
        try {
            send(target, type, state, extra)
        } catch (_: BusinessException) {
            // 对端已离线时 CALL_* 只是通知，状态已由本端清理。
        }
    }

    companion object {
        private const val NAMESPACE = "ws-call"
        private const val LIMIT = 30
        private val WINDOW: Duration = Duration.ofMinutes(1)
        private val RING_TTL: Duration = Duration.ofSeconds(60)
        private val CONNECTED_ONLY = setOf(RemoteSessionStatus.CONNECTED)
    }
}
