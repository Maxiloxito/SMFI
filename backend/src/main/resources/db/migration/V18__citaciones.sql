CREATE TABLE citations (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    document_id VARCHAR(36) NOT NULL UNIQUE,
    folio VARCHAR(48) NOT NULL UNIQUE,
    folio_status VARCHAR(20) NOT NULL,
    status VARCHAR(20) NOT NULL,
    version INT NOT NULL,
    payload MEDIUMTEXT NOT NULL,
    inspection_id VARCHAR(36) NOT NULL,
    issued_date VARCHAR(10),
    law VARCHAR(30),
    created_by VARCHAR(50) NOT NULL,
    created_at VARCHAR(30) NOT NULL,
    updated_by VARCHAR(50),
    updated_at VARCHAR(30),
    closed_at VARCHAR(30),
    archived_by VARCHAR(50),
    archived_at VARCHAR(30),
    archive_device VARCHAR(150),
    archive_reason TEXT,
    FOREIGN KEY (inspection_id) REFERENCES inspections(document_id)
);
CREATE INDEX ix_citation_search ON citations (status, issued_date, created_by);

CREATE TABLE citation_history (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    citation_id BIGINT NOT NULL,
    version INT NOT NULL,
    action VARCHAR(30) NOT NULL,
    changed_by VARCHAR(50) NOT NULL,
    changed_at VARCHAR(30) NOT NULL,
    changes MEDIUMTEXT NOT NULL,
    previous_snapshot MEDIUMTEXT NOT NULL,
    critical BOOLEAN NOT NULL DEFAULT FALSE,
    reason TEXT,
    FOREIGN KEY (citation_id) REFERENCES citations(id),
    UNIQUE (citation_id, version)
);

CREATE TABLE citation_evidence (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    citation_id BIGINT NOT NULL,
    file_name TEXT NOT NULL,
    content_type VARCHAR(40) NOT NULL,
    size_bytes INT NOT NULL,
    sha256 VARCHAR(64) NOT NULL,
    captured_at VARCHAR(30) NOT NULL,
    added_by VARCHAR(50) NOT NULL,
    added_at VARCHAR(30) NOT NULL,
    removed_at VARCHAR(30),
    bytes MEDIUMBLOB NOT NULL,
    FOREIGN KEY (citation_id) REFERENCES citations(id)
);

CREATE TABLE citation_mail_outbox (
    delivery_id VARCHAR(90) PRIMARY KEY,
    citation_id BIGINT NOT NULL,
    audience VARCHAR(20) NOT NULL,
    payload MEDIUMTEXT NOT NULL,
    available_at VARCHAR(30) NOT NULL,
    sent_at VARCHAR(30),
    FOREIGN KEY (citation_id) REFERENCES citations(id)
);
CREATE INDEX ix_citation_mail_pending ON citation_mail_outbox (sent_at, available_at);

INSERT INTO folio_sequences (document_type, next_number, updated_at) VALUES ('CITACION', 1, '2026-01-01T00:00:00.000Z');

ALTER TABLE audit_outbox ADD COLUMN details_json TEXT;
