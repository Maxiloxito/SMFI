CREATE TABLE ocr_documents (
    document_id VARCHAR(36) PRIMARY KEY,
    folio VARCHAR(48) NOT NULL UNIQUE,
    owner_id BIGINT NOT NULL,
    device_key CHAR(64) NOT NULL,
    status VARCHAR(20) NOT NULL,
    version INT NOT NULL,
    payload MEDIUMTEXT NOT NULL,
    corrections MEDIUMTEXT,
    created_at VARCHAR(30) NOT NULL,
    reviewed_at VARCHAR(30),
    FOREIGN KEY (owner_id) REFERENCES users(id)
);

CREATE TABLE ocr_evidence (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    document_id VARCHAR(36) NOT NULL,
    evidence_id VARCHAR(36) NOT NULL,
    file_name VARCHAR(64) NOT NULL,
    content_type VARCHAR(40) NOT NULL,
    size_bytes INT NOT NULL,
    sha256 CHAR(64) NOT NULL,
    captured_at VARCHAR(30) NOT NULL,
    bytes MEDIUMBLOB NOT NULL,
    FOREIGN KEY (document_id) REFERENCES ocr_documents(document_id),
    UNIQUE (document_id, evidence_id),
    UNIQUE (document_id, file_name)
);
