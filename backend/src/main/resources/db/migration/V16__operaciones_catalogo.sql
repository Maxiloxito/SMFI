CREATE TABLE catalog_mutation_receipts (
    user_id BIGINT NOT NULL,
    device_key CHAR(64) NOT NULL,
    operation_id CHAR(36) NOT NULL,
    fingerprint CHAR(64) NOT NULL,
    entity_id BIGINT NOT NULL,
    entity_version INT NOT NULL,
    catalog_version INT NOT NULL,
    PRIMARY KEY (user_id, device_key, operation_id),
    CONSTRAINT fk_catalog_mutation_user FOREIGN KEY (user_id) REFERENCES users (id)
);
