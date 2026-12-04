package com.fantasysea.clanservice.device.entity

/**
 * 设备运行系统标识。Device 只是设备，不携带角色；角色属于 remote_sessions（后端设计 §5）。
 */
enum class DevicePlatform {
    ANDROID,
    IOS,
}
