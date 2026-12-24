-- Migración V9 (entrega D, bloque 3): evidencias por fragmentos reanudables (RQ-37 pt.5).
-- SQL portable: MariaDB y H2 en modo MySQL (solo pruebas). Marcas de tiempo como texto UTC de
-- ancho fijo (Time.format), igual que el resto del backend.

-- Fragmentos recibidos de una evidencia todavía sin ensamblar. El dispositivo entra en la clave
-- (device_key = sha256 del deviceId de la sesión): dos dispositivos no mezclan sus reanudaciones.
-- total_chunks se guarda en cada fragmento porque es lo que permite calcular qué falta al reanudar:
-- el total no se deduce de los índices sueltos, lo fija el cliente al declarar el archivo.
CREATE TABLE sync_evidence_chunks (
    user_id      BIGINT       NOT NULL,
    device_key   CHAR(64)     NOT NULL,
    document_id  VARCHAR(36)  NOT NULL,
    evidence_id  VARCHAR(36)  NOT NULL,
    chunk_index  INT          NOT NULL,
    chunk_sha256 CHAR(64)     NOT NULL,
    total_chunks INT          NOT NULL,
    bytes        MEDIUMBLOB   NOT NULL,
    received_at  VARCHAR(30)  NOT NULL,
    PRIMARY KEY (user_id, device_key, document_id, evidence_id, chunk_index)
);

-- Recibo de idempotencia de una evidencia aplicada por fragmentos: guarda el id del servidor y la
-- firma del archivo completo. Reintentar el archivo ya aplicado devuelve este recibo sin crear una
-- segunda evidencia ni consumir cupo de las cinco fotos (RQ-10/RQ-37).
CREATE TABLE sync_applied_evidence (
    user_id            BIGINT      NOT NULL,
    device_key         CHAR(64)    NOT NULL,
    document_id        VARCHAR(36) NOT NULL,
    evidence_id        VARCHAR(36) NOT NULL,
    server_evidence_id BIGINT      NOT NULL,
    file_sha256        CHAR(64)    NOT NULL,
    size_bytes         INT         NOT NULL,
    applied_at         VARCHAR(30) NOT NULL,
    PRIMARY KEY (user_id, device_key, document_id, evidence_id)
);
