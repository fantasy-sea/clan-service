-- V5: 设备档案（devices）+ 多标识（device_identifiers）。
--
-- 把原来的单一 device_fingerprint_hash 迁移为 ANDROID_ID 标识，
-- 再删除旧列。迁移是非破坏性的：设备、token、绑定、会话全部保留，
-- 旧客户端继续上报 deviceFingerprint 时仍能命中同一条 ANDROID_ID 标识。

CREATE TABLE device_identifiers (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,

    -- 与 devices.id 使用相同 collation，满足外键列一致性要求。
    device_id VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,

    -- OAID / ANDROID_ID。字符串枚举，便于后续扩展。
    identifier_type VARCHAR(32) NOT NULL,

    -- 客户端 fingerprint 的二次 SHA-256，不保存原始 OAID / ANDROID_ID。
    identifier_hash VARCHAR(64) NOT NULL,

    first_seen_at DATETIME(6) NOT NULL,
    last_seen_at DATETIME(6) NOT NULL,

    -- 同一标识只能属于一个设备档案。
    UNIQUE KEY uk_device_identifier (identifier_type, identifier_hash),

    INDEX idx_device_identifiers_device (device_id),

    CONSTRAINT fk_device_identifiers_device
        FOREIGN KEY (device_id) REFERENCES devices(id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- V4 的 device_fingerprint_hash 已经是 SHA-256(客户端 fingerprint)。
-- 新客户端上报的 androidIdFingerprint 仍是 SHA-256(ANDROID_ID)，
-- 服务端再次 SHA-256 后与这里回填的值完全一致，因此历史设备无需重新注册。
INSERT INTO device_identifiers (device_id, identifier_type, identifier_hash, first_seen_at, last_seen_at)
SELECT id, 'ANDROID_ID', device_fingerprint_hash, created_at, updated_at
FROM devices;

ALTER TABLE devices DROP INDEX uk_device_fingerprint_hash;
ALTER TABLE devices DROP COLUMN device_fingerprint_hash;
