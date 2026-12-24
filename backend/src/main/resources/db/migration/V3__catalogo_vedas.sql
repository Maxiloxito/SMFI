-- Migración V3: catálogo de vedas (RQ-21 a RQ-24), áreas normalizadas, historial versionado
-- y maestro territorial semilla. SQL portable: MariaDB y H2 en modo MySQL (solo pruebas).
-- Extiende la tabla mínima `closure_periods` creada en V2 (no la redefine).

ALTER TABLE closure_periods ADD COLUMN archived BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE closure_periods ADD COLUMN version INT NOT NULL DEFAULT 1;
ALTER TABLE closure_periods ADD COLUMN comment VARCHAR(500);
ALTER TABLE closure_periods ADD COLUMN created_by VARCHAR(50) NOT NULL DEFAULT '';
ALTER TABLE closure_periods ADD COLUMN updated_by VARCHAR(50);
ALTER TABLE closure_periods ADD COLUMN updated_at VARCHAR(30);
ALTER TABLE closure_periods ADD COLUMN archived_by VARCHAR(50);
ALTER TABLE closure_periods ADD COLUMN archived_at VARCHAR(30);
ALTER TABLE closure_periods ADD COLUMN archive_reason VARCHAR(500);

-- Áreas afectadas normalizadas contra el maestro territorial (RQ-21 pt.4, RQ-23 pt.3).
CREATE TABLE closure_period_areas (
    id         BIGINT AUTO_INCREMENT PRIMARY KEY,
    closure_id BIGINT       NOT NULL,
    area_code  VARCHAR(12)  NOT NULL,
    area_name  VARCHAR(120) NOT NULL,
    CONSTRAINT fk_closure_area_period FOREIGN KEY (closure_id) REFERENCES closure_periods (id)
);

CREATE UNIQUE INDEX uq_closure_area ON closure_period_areas (closure_id, area_code);

-- Historial: una fila por alta, actualización y archivo, con diff por campo y valores previos.
CREATE TABLE closure_history (
    id                BIGINT AUTO_INCREMENT PRIMARY KEY,
    closure_id        BIGINT        NOT NULL,
    version           INT           NOT NULL,
    action            VARCHAR(20)   NOT NULL,
    changed_by        VARCHAR(50)   NOT NULL,
    changed_at        VARCHAR(30)   NOT NULL,
    changes           VARCHAR(2000) NOT NULL,
    previous_snapshot VARCHAR(4000) NOT NULL,
    CONSTRAINT fk_closure_history_period FOREIGN KEY (closure_id) REFERENCES closure_periods (id)
);

CREATE INDEX ix_closure_history ON closure_history (closure_id, version);

-- Maestro territorial semilla: regiones y macrozonas normalizadas para el área afectada.
INSERT INTO territorial_units (code, name, level, parent_code, active) VALUES
    ('CL-AP', 'Arica y Parinacota', 'REGION', NULL, TRUE),
    ('CL-TA', 'Tarapaca', 'REGION', NULL, TRUE),
    ('CL-AN', 'Antofagasta', 'REGION', NULL, TRUE),
    ('CL-AT', 'Atacama', 'REGION', NULL, TRUE),
    ('CL-CO', 'Coquimbo', 'REGION', NULL, TRUE),
    ('CL-VS', 'Valparaiso', 'REGION', NULL, TRUE),
    ('CL-RM', 'Metropolitana de Santiago', 'REGION', NULL, TRUE),
    ('CL-LI', 'Libertador General Bernardo O''Higgins', 'REGION', NULL, TRUE),
    ('CL-ML', 'Maule', 'REGION', NULL, TRUE),
    ('CL-NB', 'Nuble', 'REGION', NULL, TRUE),
    ('CL-BI', 'Biobio', 'REGION', NULL, TRUE),
    ('CL-AR', 'La Araucania', 'REGION', NULL, TRUE),
    ('CL-LR', 'Los Rios', 'REGION', NULL, TRUE),
    ('CL-LL', 'Los Lagos', 'REGION', NULL, TRUE),
    ('CL-AI', 'Aysen del General Carlos Ibanez del Campo', 'REGION', NULL, TRUE),
    ('CL-MA', 'Magallanes y de la Antartica Chilena', 'REGION', NULL, TRUE),
    ('MZ-NORTE', 'Macrozona Norte', 'MACROZONA', NULL, TRUE),
    ('MZ-CENTRO', 'Macrozona Centro', 'MACROZONA', NULL, TRUE),
    ('MZ-SUR', 'Macrozona Sur', 'MACROZONA', NULL, TRUE),
    ('MZ-AUSTRAL', 'Macrozona Austral', 'MACROZONA', NULL, TRUE);

-- Sellos de versión por catálogo (RQ-30). El catálogo de especies pasa a tener su propio
-- sello: antes compartía la clave 'CATALOGOS', que solo servía de módulo de auditoría.
UPDATE catalog_versions SET module = 'ESPECIES' WHERE module = 'CATALOGOS';
INSERT INTO catalog_versions (module, version, updated_at, updated_by) VALUES
    ('VEDAS', 0, '2026-01-01T00:00:00Z', 'migracion'),
    ('UNIDADES_TERRITORIALES', 1, '2026-01-01T00:00:00Z', 'migracion');
