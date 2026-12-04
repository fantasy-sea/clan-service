package com.fantasysea.clanservice.pairing.repository

import com.fantasysea.clanservice.pairing.entity.PairingCode
import jakarta.persistence.LockModeType
import java.time.Instant
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.data.domain.Pageable

interface PairingCodeRepository : JpaRepository<PairingCode, Long> {
    /**
     * 判断传入的哈希值是否存在
     */
    fun existsByCodeHash(codeHash: String): Boolean

    /**
    配对码有唯一性约束，重复插入会爆错。但INSERT IGNORE 可以忽略错误 不插入不报错返回0
     */
    @Modifying
    @Query(
        value = "INSERT IGNORE INTO pairing_codes (device_id, code_hash, expires_at, consumed_at, created_at) " +
            "VALUES (:deviceId, :codeHash, :expiresAt, NULL, :createdAt)",
        //INSERT IGNORE 是mysql方言，必须声明才能识别
        nativeQuery = true,
    )
    fun insertIgnoringDuplicate(
        @Param("deviceId") deviceId: String,
        @Param("codeHash") codeHash: String,
        @Param("expiresAt") expiresAt: Instant,
        @Param("createdAt") createdAt: Instant,
    ): Int

    @Query("select p from PairingCode p where p.codeHash = :codeHash")
    fun findCodeByHash(@Param("codeHash") codeHash: String): PairingCode?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from PairingCode p where p.codeHash = :codeHash")
    fun findByCodeHashForUpdate(@Param("codeHash") codeHash: String): PairingCode?

    /**
     *激活指定设备的配对码,并将该设备之前未消费的码一次都作废保证一台设备只有一个获取的配对码。
     */
    @Modifying
    @Query("update PairingCode p set p.consumedAt = :now " +
            "where p.deviceId = :deviceId and p.consumedAt is null")
    fun consumeActiveForDevice(@Param("deviceId") deviceId: String, @Param("now") now: Instant): Int

    fun findByExpiresAtBefore(cutoff: Instant, pageable: Pageable): List<PairingCode>
}
