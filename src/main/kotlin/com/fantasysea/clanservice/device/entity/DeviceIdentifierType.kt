package com.fantasysea.clanservice.device.entity

/**
 * 设备档案的稳定标识类型。
 *
 * 匹配优先级由 [com.fantasysea.clanservice.device.service.DeviceServiceImpl] 决定：
 * OAID 优先于 ANDROID_ID；枚举本身不承载顺序。
 */
enum class DeviceIdentifierType {
    OAID,
    ANDROID_ID,
}
