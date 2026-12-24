-- Migración V12 (entrega RQ-14, bloque 1): informe de cometido (borradores y consulta).
-- SQL portable: MariaDB y H2 en modo MySQL (solo pruebas). Marcas de tiempo como texto UTC de ancho fijo.
-- La tabla principal `cometido_reports` guarda el borrador del informe de cometido (RQ-14).
-- Estados: BORRADOR, LISTO_PARA_SINCRONIZAR, SINCRONIZADO, ANULADO, ARCHIVADO.
-- Tablas hijas: participantes, vehículos, evidencias (hasta 10), historial de versiones.

-- Secuencia de folios COMETIDO ya existe en V6 (folio_sequences con document_type='COMETIDO').

CREATE TABLE cometido_reports (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    document_id     VARCHAR(36)  NOT NULL,
    folio           VARCHAR(48)  NOT NULL,
    folio_status    VARCHAR(20)  NOT NULL,
    document_type   VARCHAR(30)  NOT NULL DEFAULT 'COMETIDO',
    status          VARCHAR(30)  NOT NULL,
    cometido_type   VARCHAR(50)  NOT NULL,
    event_date      VARCHAR(10)  NOT NULL,
    start_time      VARCHAR(5)   NOT NULL,
    end_time        VARCHAR(5)   NOT NULL,
    viatic_type     VARCHAR(20),
    overtime_type   VARCHAR(20),
    overtime_qty    INT,
    observations    VARCHAR(2000),
    signature_responsible MEDIUMTEXT,
    signature_vobo  MEDIUMTEXT,
    signature_refusal BOOLEAN     NOT NULL DEFAULT FALSE,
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
    CONSTRAINT uq_cometido_document UNIQUE (document_id),
    CONSTRAINT uq_cometido_folio UNIQUE (document_type, folio)
);

CREATE INDEX ix_cometido_status ON cometido_reports (status);
CREATE INDEX ix_cometido_event ON cometido_reports (event_date);
CREATE INDEX ix_cometido_updated ON cometido_reports (updated_at);

-- Participantes del cometido (lista dinámica: Programa/Institución; opcional RUT/Nombre).
CREATE TABLE cometido_participants (
    id                BIGINT AUTO_INCREMENT PRIMARY KEY,
    cometido_id       BIGINT      NOT NULL,
    program_institution VARCHAR(120) NOT NULL,
    rut               VARCHAR(12),
    full_name         VARCHAR(120),
    display_order     INT         NOT NULL DEFAULT 0,
    CONSTRAINT fk_cometido_participants_report FOREIGN KEY (cometido_id) REFERENCES cometido_reports (id) ON DELETE CASCADE
);

CREATE INDEX ix_cometido_participants_report ON cometido_participants (cometido_id);

-- Vehículos utilizados (lista dinámica: Patente, Km Inicio, Km Término).
CREATE TABLE cometido_vehicles (
    id                BIGINT AUTO_INCREMENT PRIMARY KEY,
    cometido_id       BIGINT      NOT NULL,
    plate             VARCHAR(12) NOT NULL,
    km_start          BIGINT      NOT NULL,
    km_end            BIGINT      NOT NULL,
    observations      VARCHAR(500),
    display_order     INT         NOT NULL DEFAULT 0,
    CONSTRAINT fk_cometido_vehicles_report FOREIGN KEY (cometido_id) REFERENCES cometido_reports (id) ON DELETE CASCADE
);

CREATE INDEX ix_cometido_vehicles_report ON cometido_vehicles (cometido_id);

-- Evidencias fotográficas: hasta 10 fotos, ≤ 500 KB c/u (RQ-14).
CREATE TABLE cometido_evidence (
    id                BIGINT AUTO_INCREMENT PRIMARY KEY,
    cometido_id       BIGINT       NOT NULL,
    file_name         VARCHAR(120),
    content_type      VARCHAR(40),
    size_bytes        INT,
    sha256            VARCHAR(64),
    captured_at       VARCHAR(30),
    added_by          VARCHAR(50),
    added_at          VARCHAR(30),
    bytes             MEDIUMBLOB   NOT NULL,
    CONSTRAINT fk_cometido_evidence_report FOREIGN KEY (cometido_id) REFERENCES cometido_reports (id) ON DELETE CASCADE
);

CREATE INDEX ix_cometido_evidence_report ON cometido_evidence (cometido_id);

-- Historial sellado de versiones (RQ-14 y RQ-15).
CREATE TABLE cometido_history (
    id                    BIGINT AUTO_INCREMENT PRIMARY KEY,
    cometido_id           BIGINT       NOT NULL,
    version               INT,
    action                VARCHAR(30),
    changed_by            VARCHAR(50),
    changed_at            VARCHAR(30),
    changes               VARCHAR(2000),
    previous_snapshot     VARCHAR(4000),
    critical              BOOLEAN      NOT NULL DEFAULT FALSE,
    reason                VARCHAR(500),
    CONSTRAINT fk_cometido_history_report FOREIGN KEY (cometido_id) REFERENCES cometido_reports (id)
);

CREATE INDEX ix_cometido_history_report ON cometido_history (cometido_id);