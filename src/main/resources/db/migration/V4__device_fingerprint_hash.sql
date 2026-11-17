-- V4: 设备稳定指纹哈希，用于跨清数据/重装的注册去重。
-- 按需求清空历史设备；子表通过 ON DELETE CASCADE 一并清空：
-- pairing_codes / pairing_requests / device_bindings / remote_sessions。
DELETE FROM devices;

-- 表已清空，可以直接建 NOT NULL 列并保证每台设备都有指纹。
ALTER TABLE devices
    ADD COLUMN device_fingerprint_hash VARCHAR(64) NOT NULL AFTER device_token_hash,
    ADD UNIQUE KEY uk_device_fingerprint_hash (device_fingerprint_hash);
