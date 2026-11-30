package com.fantasysea.clanservice.websocket

import java.util.concurrent.ConcurrentHashMap
import org.springframework.stereotype.Component
import org.springframework.web.socket.CloseStatus
import org.springframework.web.socket.TextMessage
import org.springframework.web.socket.WebSocketSession
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator
import tools.jackson.databind.ObjectMapper

@Component
class WebSocketConnectionRegistry(private val objectMapper: ObjectMapper) : WsEventGateway {

    companion object {
        const val REPLACED_CLOSE_CODE = 4001
        const val SEND_TIMEOUT_MS = 10_000
        const val SEND_BUFFER_BYTES = 65_536
        /** 最近一次入站帧超过该时间即视为半开连接：客户端每 20s 一个 PING，留 3 个周期余量。 */
        const val LIVENESS_TIMEOUT_MS = 60_000L
    }
    /**
     * 连接会话信息
     */
    private class Connection(val raw: WebSocketSession, val safe: WebSocketSession) {
        @Volatile
        var lastActivityMillis: Long = System.currentTimeMillis()
    }

    /**
     *  当前活跃设备连接（一个设备只保留最新一条）
     */
    private val byDevice = ConcurrentHashMap<String, Connection>()

    /** key ：sessionID value:deviceID 。存储当前设备与会话的关系*/
    private val deviceBySession = ConcurrentHashMap<String, String>()

    //包装后的 session（发送超时/缓冲装饰器缓存）
    private val safeBySession = ConcurrentHashMap<String, WebSocketSession>()
    private fun safeSession(session: WebSocketSession): WebSocketSession =
        safeBySession.computeIfAbsent(session.id) {
            ConcurrentWebSocketSessionDecorator(session, SEND_TIMEOUT_MS, SEND_BUFFER_BYTES)
        }

    fun register(deviceId: String, session: WebSocketSession): Boolean {
        // session 会话对象
        val connection = Connection(session, safeSession(session))
        deviceBySession[session.id] = deviceId
        val old = byDevice.put(deviceId, connection)
        if (old != null && old.raw.id != session.id) {
            deviceBySession.remove(old.raw.id, deviceId)
            safeBySession.remove(old.raw.id)
            runCatching { old.raw.close(CloseStatus(REPLACED_CLOSE_CODE, "Connection replaced")) }
        }
        return old != null && old.raw.id != session.id
    }

    fun send(session: WebSocketSession, message: WsOutboundMessage): Boolean {
        if (!session.isOpen) return false
        return runCatching {
            safeSession(session).sendMessage(TextMessage(objectMapper.writeValueAsString(message)))
            true
        }.getOrDefault(false)
    }

    fun remove(session: WebSocketSession): String? {
        safeBySession.remove(session.id)
        // 移除传入的会话当前的会话关系  若没有返回则说明 会话不存在或未认证
        val deviceId = deviceBySession.remove(session.id) ?: return null
        //获取到当前设备的获取会话  只有传入的键值存在时才会执行其中的函数，空值传入会报异常。判断当前的会话是否还是调用时传入的sessionId
        val removed = byDevice.computeIfPresent(deviceId) { _, current ->
                if (current.raw.id == session.id) null else current
            }
        //当前活跃的会话能够和传入的会话ID 对上且
        return if (removed == null && byDevice[deviceId]?.raw?.id != session.id) deviceId else null
    }

    fun deviceId(session: WebSocketSession): String? = deviceBySession[session.id]

    /** 收到任何已认证入站帧时刷新活跃时间；用于区分「socket 开着但对端已失联」。 */
    fun touch(deviceId: String) {
        byDevice[deviceId]?.lastActivityMillis = System.currentTimeMillis()
    }

    override fun isReachable(deviceId: String): Boolean {
        val connection = byDevice[deviceId] ?: return false
        if (!connection.raw.isOpen) return false
        return System.currentTimeMillis() - connection.lastActivityMillis <= LIVENESS_TIMEOUT_MS
    }

    override fun send(deviceId: String, message: WsOutboundMessage): Boolean {
        val connection = byDevice[deviceId] ?: return false
        if (!connection.raw.isOpen) return false
        // 半开连接上的写入通常不会立刻失败，必须先用入站活跃度判断可投递性；
        // 返回 false 时上层会缓存/对账，而不是把帧写进黑洞。
        if (System.currentTimeMillis() - connection.lastActivityMillis > LIVENESS_TIMEOUT_MS) return false
        return runCatching {
            connection.safe.sendMessage(TextMessage(objectMapper.writeValueAsString(message)))
            true
        }.getOrDefault(false)
    }

    override fun closeDevice(deviceId: String) {
        val connection = byDevice.remove(deviceId) ?: return
        deviceBySession.remove(connection.raw.id, deviceId)
        safeBySession.remove(connection.raw.id)
        runCatching { connection.raw.close(CloseStatus.NORMAL) }
    }
}
