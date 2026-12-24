-- Migración V2: catálogo de especies (RQ-25 a RQ-28), historial versionado y versiones de catálogo.
-- SQL portable: MariaDB y H2 en modo MySQL (solo pruebas).

CREATE TABLE species (
    id                    BIGINT AUTO_INCREMENT PRIMARY KEY,
    common_name           VARCHAR(120)  NOT NULL,
    scientific_name       VARCHAR(160)  NOT NULL,
    scientific_name_norm  VARCHAR(160)  NOT NULL,
    conservation_category VARCHAR(60)   NOT NULL,
    family                VARCHAR(60),
    notes                 VARCHAR(1000),
    status                VARCHAR(20)   NOT NULL DEFAULT 'ACTIVA',
    version               INT           NOT NULL DEFAULT 1,
    created_by            VARCHAR(50)   NOT NULL,
    created_at            VARCHAR(30)   NOT NULL,
    updated_by            VARCHAR(50),
    updated_at            VARCHAR(30),
    archived_by           VARCHAR(50),
    archived_at           VARCHAR(30),
    archive_reason        VARCHAR(500),
    CONSTRAINT uq_species_scientific_norm UNIQUE (scientific_name_norm)
);

CREATE INDEX ix_species_common ON species (common_name);
CREATE INDEX ix_species_status ON species (status);

-- Historial: una fila por alta, actualización y archivo. `changes` lleva el diff por campo
-- (antes → después) y `previous_snapshot` los valores previos completos (RQ-27).
CREATE TABLE species_history (
    id                BIGINT AUTO_INCREMENT PRIMARY KEY,
    species_id        BIGINT        NOT NULL,
    version           INT           NOT NULL,
    action            VARCHAR(20)   NOT NULL,
    changed_by        VARCHAR(50)   NOT NULL,
    changed_at        VARCHAR(30)   NOT NULL,
    changes           VARCHAR(2000) NOT NULL,
    previous_snapshot VARCHAR(4000) NOT NULL,
    CONSTRAINT fk_species_history_species FOREIGN KEY (species_id) REFERENCES species (id)
);

CREATE INDEX ix_species_history_species ON species_history (species_id, version);

-- Versión del catálogo por módulo: se incrementa con cada alta, actualización o archivo (RQ-25..28).
CREATE TABLE catalog_versions (
    module     VARCHAR(40) PRIMARY KEY,
    version    INT         NOT NULL,
    updated_at VARCHAR(30) NOT NULL,
    updated_by VARCHAR(50) NOT NULL
);

-- Maestro territorial normalizado (región/provincia/comuna). Lo consumirán los catálogos
-- operativos de las entregas siguientes; aún no tiene endpoints.
CREATE TABLE territorial_units (
    id          BIGINT AUTO_INCREMENT PRIMARY KEY,
    code        VARCHAR(12)  NOT NULL,
    name        VARCHAR(120) NOT NULL,
    level       VARCHAR(20)  NOT NULL,
    parent_code VARCHAR(12),
    active      BOOLEAN      NOT NULL DEFAULT TRUE,
    CONSTRAINT uq_territorial_code UNIQUE (code)
);

-- Periodos de veda. El catálogo de vedas (RQ-21 a RQ-24) queda para el siguiente paso; esta
-- tabla es la fuente de la verificación de dependencias activas de RQ-28.
CREATE TABLE closure_periods (
    id         BIGINT AUTO_INCREMENT PRIMARY KEY,
    species_id BIGINT      NOT NULL,
    status     VARCHAR(20) NOT NULL,
    starts_at  VARCHAR(30),
    ends_at    VARCHAR(30),
    created_at VARCHAR(30) NOT NULL,
    CONSTRAINT fk_closure_species FOREIGN KEY (species_id) REFERENCES species (id)
);

CREATE INDEX ix_closure_species ON closure_periods (species_id, status);