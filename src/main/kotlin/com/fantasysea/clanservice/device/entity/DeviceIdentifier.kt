package com.fantasysea.clanservice.device.entity

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Index
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import java.time.Instant
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes

/**
 * 设备档案的一个稳定标识（Device Profile identifier）。
 *
 * 一个设备档案（devices 行）可以有多个标识：OAID、ANDROID_ID，以及未来可能扩展的类型。
 * identifier_hash 是客户端上报 fingerprint 的二次 SHA-256，数据库不保存原始标识。
 *
 * deviceId 可写：当 OAID 档案与 ANDROID_ID 档案被判定为同一台设备时，需要把来源档案的
 * 标识改挂到目标档案后再删除来源档案。
 */
@Entity
@Table(
    name = "device_identifiers",
    uniqueConstraints = [
        UniqueConstraint(
            name = "uk_device_identifier",
            columnNames = ["identifier_type", "identifier_hash"],
        ),
    ],
    indexes = [
        Index(name = "idx_device_identifiers_device", columnList = "device_id"),
    ],
)
class DeviceIdentifier(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null,

    @Column(name = "device_id", nullable = false, length = 64)
    var deviceId: String,

    @Enumerated(EnumType.STRING)
    @Column(name = "identifier_type", nullable = false, length = 32)
    val type: DeviceIdentifierType,

    @Column(name = "identifier_hash", nullable = false, length = 64)
    val hash: String,

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "first_seen_at", nullable = false, updatable = false)
    val firstSeenAt: Instant,

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "last_seen_at", nullable = false)
    var lastSeenAt: Instant,
)
