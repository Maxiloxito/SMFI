-- Migración V8 (entrega D, bloque 1): el recibo de idempotencia de RQ-37 guarda el documento,
-- el folio vigente, el estado del folio y el momento de aplicar. SQL portable: MariaDB y H2 en
-- modo MySQL (solo pruebas). La PK no cambia; las columnas son nulas para no romper filas ya
-- registradas (un recibo antiguo se sirve igual, sin folio).
ALTER TABLE sync_applied_operations ADD COLUMN document_id VARCHAR(36);
ALTER TABLE sync_applied_operations ADD COLUMN folio VARCHAR(48);
ALTER TABLE sync_applied_operations ADD COLUMN folio_status VARCHAR(20);
ALTER TABLE sync_applied_operations ADD COLUMN applied_at VARCHAR(30);
