CREATE TABLE sync_applied_operations (
    user_id BIGINT NOT NULL,
    device_key CHAR(64) NOT NULL,
    operation_id VARCHAR(36) NOT NULL,
    request_hash CHAR(64) NOT NULL,
    server_version INT NOT NULL,
    PRIMARY KEY (user_id, device_key, operation_id)
);
