-- Migración V10 (entrega D, bloque 5): auditoría de sincronización registrada o recuperable
-- (RQ-38). Cada operación del lote escribe su intención de auditoría en `audit_outbox` dentro de la
-- MISMA transacción del cambio; tras el commit el servicio drena la cola hacia la cadena
-- (`audit_events`) con el mismo `AuditRepository.append`. Si el proceso muere entre el commit y el
-- drenado, la intención sigue en la tabla y el siguiente lote la recupera: el evento no se pierde.
-- SQL portable: MariaDB y H2 en modo MySQL (solo pruebas). Marcas de tiempo como texto UTC de
-- ancho fijo (Time.format), igual que el resto del backend.
CREATE TABLE audit_outbox (
    id          BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id     VARCHAR(50),
    role        VARCHAR(20),
    action      VARCHAR(50),
    module      VARCHAR(50),
    object_ref  VARCHAR(100),
    result      VARCHAR(20),
    origin      VARCHAR(20),
    device_id   VARCHAR(64),
    app_version VARCHAR(20),
    created_at  VARCHAR(30),
    queued_at   VARCHAR(30)
);
