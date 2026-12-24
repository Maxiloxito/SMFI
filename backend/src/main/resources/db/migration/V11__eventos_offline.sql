-- Migración V11 (entrega D, bloque 6): recepción y deduplicación de los eventos de auditoría que el
-- dispositivo generó sin conexión (RQ-38 pt.2). Guarda el vínculo `event_id` (UUID del cliente) →
-- evento de la cadena (`audit_events`), para que un reenvío del mismo lote se consolide sin volver a
-- agregar el evento: el primero gana (APPLIED) y los repetidos responden CONSOLIDATED conservando el
-- identificador del folio/evento. La clave (user_id, device_key, event_id) hace que dos usuarios o
-- dispositivos no interfieran. SQL portable: MariaDB y H2 en modo MySQL (pruebas). El sello de tiempo
-- es texto UTC de ancho fijo (Time.format), igual que el resto del backend.
CREATE TABLE audit_client_events (
    event_id       VARCHAR(36) NOT NULL,
    user_id        BIGINT      NOT NULL,
    device_key     CHAR(64)    NOT NULL,
    audit_event_id BIGINT      NOT NULL,
    consolidated   BOOLEAN     NOT NULL DEFAULT FALSE,
    received_at    VARCHAR(30) NOT NULL,
    PRIMARY KEY (user_id, device_key, event_id)
);
