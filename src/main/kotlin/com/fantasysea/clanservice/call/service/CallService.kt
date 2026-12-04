package com.fantasysea.clanservice.call.service

import com.fantasysea.clanservice.common.cleanup.SessionTerminatedEvent
import com.fantasysea.clanservice.common.exception.BusinessException
import com.fantasysea.clanservice.common.exception.ErrorCode
import com.fantasysea.clanservice.common.ratelimit.InMemoryRateLimiter
import com.fantasysea.clanservice.common.util.UlidGenerator
import com.fantasysea.clanservice.device.repository.DeviceRepository
import com.fantasysea.clanservice.session.dto.SessionCallResponse
import com.fantasysea.clanservice.session.entity.RemoteSessionStatus
import com.fantasysea.clanservice.session.service.SessionService
import com.fantasysea.clanservice.signaling.dto.CallPayloads
import com.fantasysea.clanservice.signaling.service.SignalCache
import com.fantasysea.clanservice.websocket.WsEventGateway
import com.fantasysea.clanservice.websocket.WsOutboundMessage
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledFuture
import org.slf4j.LoggerFactory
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
 * 线程模型：所有复合写操作（检查后写入、状态迁移、成对删除）都在 [lock] 内完成；
 * 两个 map 用 [ConcurrentHashMap] 只为让 [isCallRinging] 等只读路径免锁，不承担原子性语义。
 * 所有投递通过 [gateway] 完成，定时器回调在调度线程。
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
    // 同一 Spring bean；构造函数默认值仅为直接单测构造时提供，运行时由容器注入。
    private val signalCache: SignalCache = SignalCache(clock),
) {
    companion object {
        private const val NAMESPACE = "ws-call"
        private const val LIMIT = 30
        private val WINDOW: Duration = Duration.ofMinutes(1)

        /** 振铃等待上限；客户端本地兜底为 45 秒，正常由本端先发 CALL_TIMEOUT。 */
        private val RING_TTL: Duration = Duration.ofSeconds(30)
        /** 终态通话快照留存时间，供客户端 REST 对账补齐丢失的 WS 终态帧。 */
        private val TERMINAL_SNAPSHOT_TTL: Duration = Duration.ofMinutes(2)
        private val CONNECTED_ONLY = setOf(RemoteSessionStatus.CONNECTED)
    }

    private enum class CallPhase { RINGING, ACTIVE }
    private data class CallState(
        val callId: String,
        val sessionId: String,
        val callerId: String,
        val calleeId: String,
        @Volatile var callPhase: CallPhase,
        var timeout: ScheduledFuture<*>?,
    )
    private data class TerminalCallSnapshot(
        val callId: String,
        val status: String,
        val reason: String?,
        val expiresAt: Instant,
    )
    private val log = LoggerFactory.getLogger(CallService::class.java)
    /** 专用监视器：不锁 this，避免外部代码或 Spring 代理拿到同一把锁。 */
    private val lock = Any()
    private val bySession = ConcurrentHashMap<String, CallState>()
    private val byCallId = ConcurrentHashMap<String, CallState>()
    private val lastTerminalBySession = ConcurrentHashMap<String, TerminalCallSnapshot>()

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
        val state = CallState(callId, sessionId, deviceId, peerId, CallPhase.RINGING, null)
        synchronized(lock) {
            // 双重检查：并发请求时只有一个调用方能进入 RINGING。
            if (bySession.containsKey(sessionId)) throw BusinessException(ErrorCode.CALL_BUSY)
            // 先挂定时器再发布状态：保证 state 对外可见时 timeout 已就绪，
            // 避免与 finish() 的 null 赋值交错后遗留一个未被取消的定时任务。
            state.timeout = scheduler.schedule({ onRingTimeout(callId) }, expiresAt)
            bySession[sessionId] = state
            byCallId[callId] = state
            lastTerminalBySession.remove(sessionId)
        }

        val caller = devices.findById(deviceId).orElse(null)
        val summary = mutableMapOf<String, Any?>(
            "deviceId" to deviceId,
            "deviceName" to (caller?.deviceName ?: "对方设备"),
            "platform" to (caller?.platform?.name ?: "ANDROID"),
        )
        caller?.model?.let { summary["model"] = it }
        caller?.androidVersion?.let { summary["androidVersion"] = it }
        // 主叫方也需要拿到服务端分配的 callId，才能取消/静音/关联超时事件。
        try {
            send(deviceId, "CALL_RINGING", state,
                mapOf("expiresAt" to expiresAt)
            )
            send(peerId, "CALL_REQUEST", state, mapOf("caller" to summary, "expiresAt" to expiresAt))
        } catch (ex: Throwable) {
            finish(state)
            throw ex
        }
    }

    fun accept(deviceId: String, sessionId: String, callId: String, payload: JsonNode) {
        checkCallId(payload, callId)
        val state = requireCall(callId, sessionId, deviceId, expectCaller = false)
        synchronized(lock) {
            if (state.callPhase != CallPhase.RINGING) throw BusinessException(ErrorCode.CALL_NOT_IN_PROGRESS)
            state.callPhase = CallPhase.ACTIVE
            state.timeout?.cancel(false)
            state.timeout = null
        }
        send(state.callerId, "CALL_ACCEPT", state, emptyMap())
    }

    fun reject(deviceId: String, sessionId: String, callId: String, payload: JsonNode) {
        checkCallId(payload, callId)
        val state = requireCall(callId, sessionId, deviceId, expectCaller = false)
        val reason = payload.path("reason").asText(null)?.takeIf { it.isNotBlank() }?.take(64)
        finish(state, "REJECTED", reason)
        // 通知对端是 best-effort：主叫此时可能已离线，不应把 DEVICE_OFFLINE 返给拒绝方。
        sendQuietly(state.callerId, "CALL_REJECT", state, mapOf("reason" to reason))
    }

    fun cancel(deviceId: String, sessionId: String, callId: String, payload: JsonNode) {
        // callId 可能是客户端临时 ID（服务端未注册）；尝试按 sessionId 找正在振铃的通话。
        val state = byCallId[callId]
            ?: bySession[sessionId]?.takeIf {
                it.callerId == deviceId && it.callPhase == CallPhase.RINGING
            }
            ?: throw BusinessException(ErrorCode.CALL_NOT_IN_PROGRESS)
        if (state.sessionId != sessionId) throw BusinessException(ErrorCode.CALL_NOT_IN_PROGRESS)
        if (state.callerId != deviceId) throw BusinessException(ErrorCode.CALL_NOT_ALLOWED)
        sessions.requireRelay(deviceId, sessionId, CONNECTED_ONLY)
        finish(state, "CANCELLED", "CANCELLED")
        // 通知被叫是 best-effort：被叫离线或临时断线时不应报错给取消方。
        sendQuietly(state.calleeId, "CALL_CANCEL", state, mapOf("reason" to "CANCELLED"))
    }

    fun end(deviceId: String, sessionId: String, callId: String, payload: JsonNode) {
        checkCallId(payload, callId)
        val state = requireCall(callId, sessionId, deviceId, expectCaller = null)
        finish(state, "ENDED", "ENDED")
        // 挂断也是终态：对端瞬时离线时不向挂断方抛 DEVICE_OFFLINE，改为缓存待重连重放。
        sendQuietly(peerOf(state, deviceId), "CALL_END", state, mapOf("reason" to "ENDED"))
    }

    fun mute(deviceId: String, sessionId: String, callId: String, payload: JsonNode) {
        checkCallId(payload, callId)
        val state = requireCall(callId, sessionId, deviceId, expectCaller = null)
        if (state.callPhase != CallPhase.ACTIVE) throw BusinessException(ErrorCode.CALL_NOT_IN_PROGRESS)
        val muted = CallPayloads.muted(payload)
        send(peerOf(state, deviceId), "CALL_MUTE", state, mapOf("muted" to muted))
    }

    /** 当前会话是否有处于呼叫等待（RINGING）状态的通话。 */
    fun isCallRinging(sessionId: String): Boolean =
        bySession[sessionId]?.callPhase == CallPhase.RINGING

    /** 返回会话当前通话或最近一次终态快照，供客户端 REST 对账。 */
    fun callStateForSession(sessionId: String): SessionCallResponse? {
        bySession[sessionId]?.let { active ->
            return SessionCallResponse(active.callId, active.callPhase.name)
        }
        val terminal = lastTerminalBySession[sessionId] ?: return null
        if (!terminal.expiresAt.isAfter(clock.instant())) {
            lastTerminalBySession.remove(sessionId, terminal)
            return null
        }
        return SessionCallResponse(terminal.callId, terminal.status, terminal.reason)
    }

    /** 会话结束/失败时清理通话，并通知对端，避免残留 RINGING/ACTIVE 状态。 */
    @EventListener
    fun onSessionTerminated(event: SessionTerminatedEvent) {
        lastTerminalBySession.remove(event.sessionId)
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
            if (current.callPhase != CallPhase.RINGING) return@synchronized null
            bySession.remove(current.sessionId, current)
            byCallId.remove(callId, current)
            current.timeout?.cancel(false)
            current.timeout = null
            lastTerminalBySession[current.sessionId] = TerminalCallSnapshot(
                callId = current.callId,
                status = "TIMEOUT",
                reason = "RING_TIMEOUT",
                expiresAt = clock.instant().plus(TERMINAL_SNAPSHOT_TTL),
            )
            current
        } ?: return
        sendQuietly(state.callerId, "CALL_TIMEOUT", state, mapOf("reason" to "RING_TIMEOUT"))
        sendQuietly(state.calleeId, "CALL_CANCEL", state, mapOf("reason" to "RING_TIMEOUT"))
    }

    private fun finish(state: CallState, terminalStatus: String? = null, reason: String? = null) {
        synchronized(lock) {
            bySession.remove(state.sessionId, state)
            byCallId.remove(state.callId, state)
            state.timeout?.cancel(false)
            state.timeout = null
            if (terminalStatus != null) {
                lastTerminalBySession[state.sessionId] = TerminalCallSnapshot(
                    callId = state.callId,
                    status = terminalStatus,
                    reason = reason,
                    expiresAt = clock.instant().plus(TERMINAL_SNAPSHOT_TTL),
                )
            }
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

    /**
     * 终态 CALL_* 必须先入重放缓存再投递。
     *
     * 拒绝/取消/超时/挂断时的"对端离线"不应让用户看到误导电离线弹窗：本端状态已收敛，
     * 对端重连认证后由 [SignalCache] 补发这帧；客户端 ACK 后会从缓存移除。
     */
    private fun sendQuietly(target: String, type: String, state: CallState, extra: Map<String, Any?>) {
        val payload = extra.toMutableMap().apply { put("callId", state.callId) }
        val message = WsOutboundMessage(
            type = type,
            requestId = state.callId,
            sessionId = state.sessionId,
            timestamp = clock.millis(),
            payload = payload,
        )
        signalCache.put(target, message)
        runCatching { gateway.send(target, message) }
            .onFailure { log.warn("Reliable call event delivery failed type={} target={}", type, target, it) }
    }
}
