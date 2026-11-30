package com.fantasysea.clanservice.signaling.service

import com.fantasysea.clanservice.websocket.WsOutboundMessage
import java.time.Clock
import java.util.concurrent.ConcurrentLinkedQueue
import org.springframework.stereotype.Component

/**
 * 短时信令重放缓存。
 *
 * 服务端原本只做瞬时转发：客户端切后台导致 WebSocket 断连时，落在断连窗口内的
 * offer/answer/ICE 会永久丢失，对端 20 秒协商超时后提示"通话建立失败"。
 * 这里按目标设备缓存 30 秒内的信令，连接重新认证后按设备重放一次并重收 ACK。
 *
 * 缓存有 TTL 与条数上限；会话结束时由 WsMessageRouter 主动清理，不做持久化。
 */
@Component
class SignalCache(private val clock: Clock) {
    private data class Pending(
        val targetDeviceId: String,
        val sessionId: String?,
        val message: WsOutboundMessage,
        val expiresAtMs: Long,
    )

    private val pending = ConcurrentLinkedQueue<Pending>()

    /** 在投递前后都写入：对端离线时也能在其重连后补投。 */
    fun put(targetDeviceId: String, message: WsOutboundMessage) {
        val requestId = message.requestId?.takeIf { it.isNotBlank() } ?: return
        prune()
        pending.add(Pending(targetDeviceId, message.sessionId, message, clock.millis() + TTL_MS))
        evictIfNeeded()
    }

    fun ack(requestId: String) {
        if (requestId.isBlank()) return
        pending.removeIf { it.message.requestId == requestId }
    }

    /** 连接重建后取出该设备未确认的信令；取出即删除，避免重复重放。 */
    fun drainForDevice(deviceId: String): List<WsOutboundMessage> {
        prune()
        val drained = mutableListOf<WsOutboundMessage>()
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.targetDeviceId == deviceId) {
                drained += entry.message
                iterator.remove()
            }
        }
        return drained
    }

    /**
     * 该设备当前待重放的帧（不删除）。
     * 重放时先发送、成功后再 [ack]；发送失败保留条目等下一次重连，而不是直接丢帧。
     */
    fun pendingForDevice(deviceId: String): List<WsOutboundMessage> {
        prune()
        return pending.filter { it.targetDeviceId == deviceId }.map { it.message }
    }

    /**
     * 超上限时优先淘汰 ICE，绝不让 offer/answer 被候选帧挤掉。
     * 仍不足时才按到达顺序丢最旧条目。
     */
    private fun evictIfNeeded() {
        if (pending.size <= MAX_ENTRIES) return
        val iterator = pending.iterator()
        while (pending.size > MAX_ENTRIES && iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.message.type in ICE_TYPES) iterator.remove()
        }
        while (pending.size > MAX_ENTRIES) pending.poll()
    }

    fun clearSession(sessionId: String) {
        pending.removeIf { it.sessionId == sessionId }
    }

    /**
     * 通话终态只应清理该会话残留的 SDP/ICE，不能删掉刚入队的 CALL_REJECT/CALL_CANCEL/CALL_END：
     * 否则对端恰好离线时会漏掉终态，重新在线后仍停在"正在呼叫"弹窗。
     */
    fun clearSessionSignals(sessionId: String) {
        pending.removeIf { it.sessionId == sessionId && it.message.type in SIGNAL_TYPES }
    }

    private fun prune() {
        val now = clock.millis()
        pending.removeIf { it.expiresAtMs <= now }
    }

    companion object {
        const val TTL_MS = 30_000L
        const val MAX_ENTRIES = 128
        private val SIGNAL_TYPES = setOf("WEBRTC_OFFER", "WEBRTC_ANSWER", "ICE_CANDIDATE")
        private val ICE_TYPES = setOf("ICE_CANDIDATE")
    }
}
