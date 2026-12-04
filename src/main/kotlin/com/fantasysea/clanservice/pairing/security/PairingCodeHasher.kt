package com.fantasysea.clanservice.pairing.security

import java.nio.charset.StandardCharsets
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component

@ConfigurationProperties(prefix = "clan.pairing")
data class PairingProperties(var hmacKey: String = "")

@Component
class PairingCodeHasher(properties: PairingProperties) {
    /**
     * 生成HMAC哈希使用的密钥
     */
    private val key = properties.hmacKey.toByteArray(StandardCharsets.UTF_8).also {
        //如果密钥转为字节码数组后长度小于32位将会抛出错误
        require(it.size >= 32) { "clan.pairing.hmac-key must contain at least 32 UTF-8 bytes" }
    }

    /**
        将配对码转为哈希
     */
    fun hash(code: String): String {

        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(code.toByteArray(StandardCharsets.US_ASCII)).joinToString("") { "%02x".format(it) }
    }
}
