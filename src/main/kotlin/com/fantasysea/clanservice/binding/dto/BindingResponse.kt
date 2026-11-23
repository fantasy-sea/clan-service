package com.fantasysea.clanservice.binding.dto

import com.fantasysea.clanservice.device.entity.DevicePlatform
import java.time.Instant

data class BindingResponse(
    val deviceId: String,
    val deviceName: String,
    /**
     * 设备标识
     */
    val platform: DevicePlatform,
    val model: String?,
    val androidVersion: String?,
    val online: Boolean,
    val lastSeenAt: Instant?,
    /**
     * 绑定时间
     */
    val boundAt: Instant,
    val createdAt: Instant?,
)

data class DeviceSummary(
    val deviceId: String,
    val deviceName: String,
    /**
     * 设备标识
     */
    val platform: DevicePlatform,
    val model: String?,
    val androidVersion: String?,
)
