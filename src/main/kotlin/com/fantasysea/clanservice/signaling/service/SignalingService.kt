package com.fantasysea.clanservice.signaling.service

import com.fantasysea.clanservice.common.cleanup.SessionTerminatedEvent
import com.fantasysea.clanservice.common.exception.BusinessException
import com.fantasysea.clanservice.common.exception.ErrorCode
import com.fantasysea.clanservice.common.ratelimit.InMemoryRateLimiter
import com.fantasysea.clanservice.session.entity.RemoteSessionStatus
import com.fantasysea.clanservice.session.service.SessionService
import com.fantasysea.clanservice.signaling.dto.IceCandidatePayload
import com.fantasysea.clanservice.signaling.dto.SdpPayload
import com.fantasysea.clanservice.websocket.WsEventGateway
import com.fantasysea.clanservice.websocket.WsOutboundMessage
import java.time.Clock
import java.time.Duration
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode

/**
 * P4 WebRTC 信令转发。
 *
 * 服务端不解析 SDP/ICE，只校验会话状态、方向、大小后转发给对端；
 * 视频媒体由两端 WebRTC（必要时经独立 TURN）直接传输。
 *
 * 为覆盖客户端切后台造成的瞬时断连，转发帧会在 [SignalCache] 中短时留存，
 * 连接重建时按设备重放一次；缓存不改变转发方向与权限校验。
 */
@Service
class SignalingService(
    private val sessions: SessionService,
    private val gateway: WsEventGateway,
    private val rateLimiter: InMemoryRateLimiter,
    private val clock: Clock,
    private val signalCache: SignalCache = SignalCache(clock),
) {
    fun offer(deviceId: String, requestId: String?, sessionId: String, payload: JsonNode) {
        rateLimiter.check(NAMESPACE, deviceId, LIMIT, WINDOW)
        val relay = sessions.requireRelay(deviceId, sessionId, CONNECTING_OR_CONNECTED)
        if (deviceId != relay.controllerDeviceId) throw BusinessException(ErrorCode.SESSION_NOT_ALLOWED)
        val sdp = SdpPayload.parse(payload)
        send(relay.controlledDeviceId, "WEBRTC_OFFER", requestId, sessionId, sdp.toPayload())
    }

    fun answer(deviceId: String, requestId: String?, sessionId: String, payload: JsonNode) {
        rateLimiter.check(NAMESPACE, deviceId, LIMIT, WINDOW)
        val relay = sessions.requireRelay(deviceId, sessionId, CONNECTING_OR_CONNECTED)
        if (deviceId != relay.controlledDeviceId) throw BusinessException(ErrorCode.SESSION_NOT_ALLOWED)
        val sdp = SdpPayload.parse(payload)
        send(relay.controllerDeviceId, "WEBRTC_ANSWER", requestId, sessionId, sdp.toPayload())
    }

    fun iceCandidate(deviceId: String, requestId: String?, sessionId: String, payload: JsonNode) {
        rateLimiter.check(NAMESPACE, deviceId, LIMIT, WINDOW)
        val relay = sessions.requireRelay(deviceId, sessionId, CONNECTING_OR_CONNECTED)
        val candidate = IceCandidatePayload.parse(payload)
        send(relay.peerOf(deviceId), "ICE_CANDIDATE", requestId, sessionId, candidate.toPayload())
    }

    private fun send(targetDeviceId: String, type: String, requestId: String?, sessionId: String, payload: Any) {
        val message = WsOutboundMessage(
            type = type,
            requestId = requestId,
            sessionId = sessionId,
            timestamp = clock.millis(),
            payload = payload,
        )
        // 缓存先于投递：对端此刻离线时，重连后仍有机会收到该帧。
        signalCache.put(targetDeviceId, message)
        val delivered = gateway.send(targetDeviceId, message)
        if (!delivered) throw BusinessException(ErrorCode.DEVICE_OFFLINE)
    }

    fun ack(requestId: String) = signalCache.ack(requestId)

    fun replayForDevice(deviceId: String) {
        // 先发送、成功后再删；发送失败保留条目等下一次重连，避免重连瞬间的抖动把帧丢光。
        signalCache.pendingForDevice(deviceId).forEach { message ->
            if (gateway.send(deviceId, message)) {
                message.requestId?.let(signalCache::ack)
            }
        }
    }

    fun clearSession(sessionId: String) = signalCache.clearSession(sessionId)

    /** 通话终态只清 SDP/ICE，保留刚入队的 CALL_* 终态帧等待重连重放。 */
    fun clearSessionSignals(sessionId: String) = signalCache.clearSessionSignals(sessionId)

    /** 会话进入终态时自动清理该会话残留的 SDP 与 ICE 候选缓存，防止新会话被重放脏信令。 */
    @EventListener
    fun onSessionTerminated(event: SessionTerminatedEvent) {
        clearSession(event.sessionId)
    }

    companion object {
        const val NAMESPACE = "ws-signaling"
        const val LIMIT = 120
        val WINDOW: Duration = Duration.ofMinutes(1)
        private val CONNECTING_OR_CONNECTED = setOf(RemoteSessionStatus.CONNECTING, RemoteSessionStatus.CONNECTED)
    }
}
