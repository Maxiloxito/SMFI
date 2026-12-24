-- Migración V6: inspecciones (RQ-10 a RQ-12) y folios secuenciales/reservados/provisionales
-- (RQ-18) de la entrega C. SQL portable: MariaDB y H2 en modo MySQL (solo pruebas).
-- Marcas de tiempo como texto UTC de ancho fijo (Time.format), igual que el resto del backend.

-- Secuencia por tipo de documento. La asignación es atómica: se incrementa dentro de la
-- transacción de alta y se lee el nuevo valor (R1).
CREATE TABLE folio_sequences (
    document_type VARCHAR(30) PRIMARY KEY,
    next_number   BIGINT      NOT NULL,
    updated_at    VARCHAR(30) NOT NULL
);

INSERT INTO folio_sequences (document_type, next_number, updated_at) VALUES
    ('INSPECCION', 1, '2026-01-01T00:00:00.000Z'),
    ('CONTROL_DESEMBARQUE', 1, '2026-01-01T00:00:00.000Z'),
    ('COMPROBANTE', 1, '2026-01-01T00:00:00.000Z'),
    ('COMETIDO', 1, '2026-01-01T00:00:00.000Z');

-- Documento oficial de inspección (RQ-10). Las columnas de auditoría de fila replican el
-- patrón del catálogo de especies (creado/modificado/archivado por y en).
CREATE TABLE inspections (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    document_id     VARCHAR(36)  NOT NULL,
    folio           VARCHAR(48)  NOT NULL,
    folio_status    VARCHAR(20)  NOT NULL,
    document_type   VARCHAR(30)  NOT NULL DEFAULT 'INSPECCION',
    status          VARCHAR(30)  NOT NULL,
    comuna          VARCHAR(40)  NOT NULL,
    rut             VARCHAR(12)  NOT NULL,
    lugar           VARCHAR(80)  NOT NULL,
    place_type      VARCHAR(20)  NOT NULL,
    cr              BOOLEAN      NOT NULL DEFAULT FALSE,
    pr              BOOLEAN      NOT NULL DEFAULT FALSE,
    admin_measure   VARCHAR(20)  NOT NULL,
    unit            VARCHAR(120) NOT NULL,
    tool            VARCHAR(120) NOT NULL,
    event_date      VARCHAR(10)  NOT NULL,
    event_time      VARCHAR(5)   NOT NULL,
    observations    VARCHAR(2000),
    signature       MEDIUMTEXT,
    cometido_number VARCHAR(40),
    version         INT          NOT NULL DEFAULT 1,
    review_pending  BOOLEAN      NOT NULL DEFAULT FALSE,
    review_reason   VARCHAR(500),
    reviewed_by     VARCHAR(50),
    reviewed_at     VARCHAR(30),
    created_by      VARCHAR(50)  NOT NULL,
    created_at      VARCHAR(30)  NOT NULL,
    updated_by      VARCHAR(50),
    updated_at      VARCHAR(30),
    archived_by     VARCHAR(50),
    archived_at     VARCHAR(30),
    archive_reason  VARCHAR(500),
    CONSTRAINT uq_inspections_document UNIQUE (document_id),
    CONSTRAINT uq_inspections_folio UNIQUE (document_type, folio)
);

CREATE INDEX ix_inspections_status ON inspections (status);
CREATE INDEX ix_inspections_event ON inspections (event_date, event_time);
CREATE INDEX ix_inspections_updated ON inspections (updated_at);

-- Área de fiscalización: especies del catálogo existente, únicas por par (RQ-10).
CREATE TABLE inspection_species (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    inspection_id BIGINT NOT NULL,
    species_id    BIGINT NOT NULL,
    CONSTRAINT fk_inspection_species_inspection FOREIGN KEY (inspection_id) REFERENCES inspections (id),
    CONSTRAINT fk_inspection_species_species FOREIGN KEY (species_id) REFERENCES species (id),
    CONSTRAINT uq_inspection_species UNIQUE (inspection_id, species_id)
);

-- Fiscalizadores presentes, validados contra `users` habilitados (RQ-10).
CREATE TABLE inspection_inspectors (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    inspection_id BIGINT      NOT NULL,
    username      VARCHAR(50) NOT NULL,
    CONSTRAINT fk_inspection_inspectors_inspection FOREIGN KEY (inspection_id) REFERENCES inspections (id),
    CONSTRAINT uq_inspection_inspectors UNIQUE (inspection_id, username)
);

-- Evidencias fotográficas: hasta 5 por informe, <= 500 KB cada una (RQ-10).
CREATE TABLE inspection_evidence (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    inspection_id BIGINT       NOT NULL,
    file_name     VARCHAR(120),
    content_type  VARCHAR(40),
    size_bytes    INT,
    sha256        VARCHAR(64),
    captured_at   VARCHAR(30),
    added_by      VARCHAR(50),
    added_at      VARCHAR(30),
    bytes         MEDIUMBLOB   NOT NULL,
    CONSTRAINT fk_inspection_evidence_inspection FOREIGN KEY (inspection_id) REFERENCES inspections (id)
);

-- Historial sellado de versiones (RQ-10 y RQ-12).
CREATE TABLE inspection_history (
    id                BIGINT AUTO_INCREMENT PRIMARY KEY,
    inspection_id     BIGINT       NOT NULL,
    version           INT,
    action            VARCHAR(30),
    changed_by        VARCHAR(50),
    changed_at        VARCHAR(30),
    changes           VARCHAR(2000),
    previous_snapshot VARCHAR(4000),
    critical          BOOLEAN      NOT NULL DEFAULT FALSE,
    reason            VARCHAR(500),
    CONSTRAINT fk_inspection_history_inspection FOREIGN KEY (inspection_id) REFERENCES inspections (id)
);

-- Folios emitidos/reservados/usados/devueltos por tipo de documento (RQ-18).
CREATE TABLE folios (
    id             BIGINT AUTO_INCREMENT PRIMARY KEY,
    document_type  VARCHAR(30) NOT NULL,
    folio          VARCHAR(48) NOT NULL,
    status         VARCHAR(20) NOT NULL,
    device_id      VARCHAR(64) NOT NULL DEFAULT '',
    reservation_id BIGINT,
    document_id    VARCHAR(36),
    assigned_at    VARCHAR(30),
    used_at        VARCHAR(30),
    CONSTRAINT uq_folios_document_folio UNIQUE (document_type, folio)
);

CREATE INDEX ix_folios_device ON folios (device_id, document_type, status);

-- Reservas de rango (pool local del dispositivo, RQ-18 pt.7).
CREATE TABLE folio_reservations (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    document_type VARCHAR(30) NOT NULL,
    device_id     VARCHAR(64) NOT NULL,
    range_from    BIGINT      NOT NULL,
    range_to      BIGINT      NOT NULL,
    reserved_at   VARCHAR(30),
    reserved_by   VARCHAR(50)
);

-- Idempotencia de la asignación de folios (RQ-18 pt.10). La clave se acota al dispositivo que la
-- envía: dos dispositivos con el mismo texto de clave son asignaciones independientes.
CREATE TABLE folio_idempotency (
    idempotency_key VARCHAR(64) NOT NULL,
    device_id       VARCHAR(64) NOT NULL DEFAULT '',
    document_type   VARCHAR(30),
    folio           VARCHAR(48),
    created_at      VARCHAR(30),
    CONSTRAINT pk_folio_idempotency PRIMARY KEY (idempotency_key, device_id)
);

-- Bitácora de remapeo de folios provisionales (RQ-18 pt.6).
CREATE TABLE folio_remaps (
    id               BIGINT AUTO_INCREMENT PRIMARY KEY,
    document_type    VARCHAR(30) NOT NULL,
    document_id      VARCHAR(36) NOT NULL,
    local_folio      VARCHAR(48),
    definitive_folio VARCHAR(48),
    reason           VARCHAR(30),
    remapped_by      VARCHAR(50),
    device_id        VARCHAR(64),
    remapped_at      VARCHAR(30)
);

CREATE INDEX ix_folio_remaps_document ON folio_remaps (document_type, document_id);
