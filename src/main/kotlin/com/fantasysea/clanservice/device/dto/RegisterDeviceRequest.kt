package com.fantasysea.clanservice.device.dto

import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size

data class RegisterDeviceRequest(
    @field:NotBlank(message = "deviceName must not be blank")
    @field:Size(max = 128, message = "deviceName must be at most 128 characters")
    val deviceName: String,

    @field:NotBlank(message = "platform must not be blank")
    @field:Size(max = 32, message = "platform must be at most 32 characters")
    val platform: String,

    @field:Size(max = 128, message = "model must be at most 128 characters")
    val model: String? = null,

    @field:Size(max = 64, message = "androidVersion must be at most 64 characters")
    val androidVersion: String? = null,

    /**
     * OAID 的客户端 fingerprint：SHA-256(trim(lowercase(OAID))) 的 64 位小写 hex。
     * 可选；OAID 不可用时客户端不发送该字段。
     */
    @field:Pattern(
        regexp = "^[0-9a-fA-F]{64}$",
        message = "oaidFingerprint must be 64 hex characters",
    )
    val oaidFingerprint: String? = null,

    /**
     * ANDROID_ID 的客户端 fingerprint：SHA-256(trim(ANDROID_ID)) 的 64 位小写 hex。
     * 与 [deviceFingerprint] 至少提供一个；二者同时提供时必须一致。
     */
    @field:Pattern(
        regexp = "^[0-9a-fA-F]{64}$",
        message = "androidIdFingerprint must be 64 hex characters",
    )
    val androidIdFingerprint: String? = null,

    /**
     * 旧版客户端的兼容字段，语义等同 [androidIdFingerprint]。
     *
     * 旧客户端上报的是任意 ≤128 字符的客户端 fingerprint（当前 Android 客户端为
     * SHA-256(ANDROID_ID)），服务端仍按旧规则 trim + lowercase 后做二次 SHA-256，
     * 因此不能强制 64 位，否则会破坏已部署客户端。
     */
    @field:Size(max = 128, message = "deviceFingerprint must be at most 128 characters")
    val deviceFingerprint: String? = null,
)
