ALTER TABLE cometido_reports ADD COLUMN activities VARCHAR(2000);
ALTER TABLE cometido_reports ADD COLUMN signature_responsible_at VARCHAR(30);
ALTER TABLE cometido_reports ADD COLUMN signature_vobo_at VARCHAR(30);
ALTER TABLE cometido_reports ADD COLUMN signature_refusal_at VARCHAR(30);
ALTER TABLE cometido_history MODIFY COLUMN changes MEDIUMTEXT;
ALTER TABLE cometido_history MODIFY COLUMN previous_snapshot MEDIUMTEXT;

CREATE TABLE landing_controls (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    document_id VARCHAR(36) NOT NULL UNIQUE,
    folio VARCHAR(48) NOT NULL UNIQUE,
    folio_status VARCHAR(20) NOT NULL,
    status VARCHAR(30) NOT NULL,
    version INT NOT NULL DEFAULT 1,
    payload MEDIUMTEXT NOT NULL,
    created_by VARCHAR(50) NOT NULL,
    created_at VARCHAR(30) NOT NULL,
    updated_by VARCHAR(50),
    updated_at VARCHAR(30),
    closed_at VARCHAR(30),
    archived_by VARCHAR(50),
    archived_at VARCHAR(30),
    archive_reason VARCHAR(500)
);

CREATE INDEX ix_landing_owner ON landing_controls (created_by, updated_at);

CREATE TABLE landing_history (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    landing_id BIGINT NOT NULL,
    version INT NOT NULL,
    action VARCHAR(30) NOT NULL,
    changed_by VARCHAR(50) NOT NULL,
    changed_at VARCHAR(30) NOT NULL,
    changes MEDIUMTEXT NOT NULL,
    previous_snapshot MEDIUMTEXT NOT NULL,
    critical BOOLEAN NOT NULL DEFAULT FALSE,
    reason VARCHAR(500),
    CONSTRAINT fk_landing_history_document FOREIGN KEY (landing_id) REFERENCES landing_controls (id)
);

CREATE UNIQUE INDEX uq_landing_version ON landing_history (landing_id, version);

CREATE TABLE landing_evidence (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    landing_id BIGINT NOT NULL,
    file_name VARCHAR(120) NOT NULL,
    content_type VARCHAR(40) NOT NULL,
    size_bytes INT NOT NULL,
    sha256 VARCHAR(64) NOT NULL,
    captured_at VARCHAR(30) NOT NULL,
    added_by VARCHAR(50) NOT NULL,
    added_at VARCHAR(30) NOT NULL,
    bytes MEDIUMBLOB NOT NULL,
    CONSTRAINT fk_landing_evidence_document FOREIGN KEY (landing_id) REFERENCES landing_controls (id)
);

CREATE INDEX ix_landing_evidence ON landing_evidence (landing_id);
