package com.fantasysea.clanservice.websocket

data class WsOutboundMessage(
    val type: String,
    val requestId: String? = null,
    val sessionId: String? = null,
    val timestamp: Long,
    val payload: Any? = null,
)

/** 设备连接的可投递性判定结果。 */
enum class WsReachability {
    /** 连接存在、socket 打开且入站活跃，可投递。 */
    REACHABLE,

    /** 设备没有注册中的连接。 */
    NOT_REGISTERED,

    /** 连接已注册，但底层 socket 已关闭。 */
    SESSION_CLOSED,

    /** socket 仍打开，但最近一次入站帧超过活跃窗口，按半开连接处理。 */
    STALE,

    /** 仅由未覆盖 [WsEventGateway.reachability] 的实现返回：只知道不可达，无法区分原因。 */
    UNKNOWN;

    val isReachable: Boolean get() = this == REACHABLE
}

interface WsEventGateway {
    fun isReachable(deviceId: String): Boolean

    /**
     * 在布尔结果之外给出不可达原因。默认实现兼容只提供布尔判定的实现（返回 [UNKNOWN]），
     * 需要区分原因的调用方应在具体实现中覆盖此方法。
     */
    fun reachability(deviceId: String): WsReachability =
        if (isReachable(deviceId)) WsReachability.REACHABLE else WsReachability.UNKNOWN

    fun send(deviceId: String, message: WsOutboundMessage): Boolean
    fun closeDevice(deviceId: String)
}
