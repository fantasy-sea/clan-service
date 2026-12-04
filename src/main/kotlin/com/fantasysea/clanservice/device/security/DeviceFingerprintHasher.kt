package com.fantasysea.clanservice.device.security

import java.security.MessageDigest
import org.springframework.stereotype.Component

/**
 * 用于给设备认证信息做哈希加密
 * 设备标识 fingerprint 的入库哈希。
 *
 * 客户端上报的 fingerprint 本身已经是 OAID / ANDROID_ID 的 SHA-256；服务端再存一次
 * SHA-256，使数据库中的值不能直接拿来调用注册接口重放（与 device_token_hash 同一原则）。
 *
 * 文件名保留历史命名，但它同时服务 OAID 与 ANDROID_ID 两种设备标识。
 */
@Component
class DeviceFingerprintHasher {

    fun hash(fingerprint: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(fingerprint.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte -> "%02x".format(byte) }
    }
}
