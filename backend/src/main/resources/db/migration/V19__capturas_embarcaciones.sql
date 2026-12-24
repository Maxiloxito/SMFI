CREATE TABLE capture_records (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    document_id VARCHAR(36) NOT NULL UNIQUE,
    folio VARCHAR(48) NOT NULL UNIQUE,
    folio_status VARCHAR(20) NOT NULL,
    status VARCHAR(30) NOT NULL,
    version INT NOT NULL,
    payload MEDIUMTEXT NOT NULL,
    created_by VARCHAR(50) NOT NULL,
    created_at VARCHAR(30) NOT NULL,
    updated_at VARCHAR(30),
    updated_by VARCHAR(50)
);

CREATE INDEX ix_capture_owner ON capture_records (created_by, updated_at);

CREATE TABLE capture_history (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    capture_id BIGINT NOT NULL,
    version INT NOT NULL,
    action VARCHAR(30) NOT NULL,
    changed_by VARCHAR(50) NOT NULL,
    changed_at VARCHAR(30) NOT NULL,
    changes MEDIUMTEXT NOT NULL,
    previous_snapshot MEDIUMTEXT NOT NULL,
    critical BOOLEAN NOT NULL DEFAULT FALSE,
    reason VARCHAR(500),
    CONSTRAINT fk_capture_history_record FOREIGN KEY (capture_id) REFERENCES capture_records (id)
);

CREATE UNIQUE INDEX uq_capture_version ON capture_history (capture_id, version);

CREATE TABLE capture_evidence (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    capture_id BIGINT NOT NULL,
    file_name VARCHAR(120) NOT NULL,
    content_type VARCHAR(40) NOT NULL,
    size_bytes INT NOT NULL,
    sha256 VARCHAR(64) NOT NULL,
    captured_at VARCHAR(30) NOT NULL,
    added_by VARCHAR(50) NOT NULL,
    added_at VARCHAR(30) NOT NULL,
    bytes MEDIUMBLOB NOT NULL,
    CONSTRAINT fk_capture_evidence_record FOREIGN KEY (capture_id) REFERENCES capture_records (id)
);

CREATE TABLE capture_vessels (
    vessel_key VARCHAR(125) PRIMARY KEY,
    vessel_name VARCHAR(120) NOT NULL,
    registration_number VARCHAR(120),
    active BOOLEAN NOT NULL DEFAULT TRUE
);

CREATE TABLE capture_quotas (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    species_id BIGINT NOT NULL,
    area_code VARCHAR(12),
    vessel_key VARCHAR(125),
    starts_on VARCHAR(10) NOT NULL,
    ends_on VARCHAR(10) NOT NULL,
    limit_kg DECIMAL(18,3) NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    CONSTRAINT fk_capture_quota_species FOREIGN KEY (species_id) REFERENCES species (id),
    CONSTRAINT ck_capture_quota_positive CHECK (limit_kg > 0 AND starts_on <= ends_on)
);

CREATE TABLE capture_protected_species (
    species_id BIGINT PRIMARY KEY,
    normative_reference VARCHAR(240) NOT NULL,
    CONSTRAINT fk_capture_protection_species FOREIGN KEY (species_id) REFERENCES species (id)
);

INSERT INTO folio_sequences (document_type, next_number, updated_at) VALUES ('CAPTURA', 1, '2026-01-01T00:00:00.000Z');
