-- Migración V5: veda programada (RQ-23 pt.5). Un cambio con fecha de inicio futura no reescribe la
-- fila vigente: se guarda aparte y rige desde su `starts_at`, cuando la lectura la deriva (no hay
-- promoción diferida: el estado y la ventana efectiva se calculan en la consulta contra `now`).
-- SQL portable: MariaDB y H2 en modo MySQL (solo pruebas).

CREATE TABLE closure_pending (
    closure_id BIGINT PRIMARY KEY,
    starts_at  VARCHAR(30)  NOT NULL,
    ends_at    VARCHAR(30)  NOT NULL,
    comment    VARCHAR(500),
    version    INT          NOT NULL,
    created_by VARCHAR(50)  NOT NULL,
    created_at VARCHAR(30)  NOT NULL,
    CONSTRAINT fk_closure_pending_period FOREIGN KEY (closure_id) REFERENCES closure_periods (id)
);

-- Áreas de la versión programada, normalizadas contra el maestro territorial (RQ-23 pt.3).
CREATE TABLE closure_pending_areas (
    id         BIGINT AUTO_INCREMENT PRIMARY KEY,
    closure_id BIGINT       NOT NULL,
    area_code  VARCHAR(12)  NOT NULL,
    area_name  VARCHAR(120) NOT NULL,
    CONSTRAINT fk_closure_pending_area FOREIGN KEY (closure_id) REFERENCES closure_pending (closure_id)
);

CREATE UNIQUE INDEX uq_closure_pending_area ON closure_pending_areas (closure_id, area_code);
