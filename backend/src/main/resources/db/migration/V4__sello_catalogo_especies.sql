-- Migración V4: sello del catálogo de especies. La app necesita consultar el catálogo ESPECIES
-- (RQ-30) desde una base nueva aunque todavía no exista ninguna especie; antes el sello nacía con
-- la primera alta. `NOT EXISTS` la deja idempotente cuando un MariaDB ya migrado trae la fila.
-- SQL portable: MariaDB y H2 en modo MySQL (solo pruebas).
INSERT INTO catalog_versions (module, version, updated_at, updated_by)
SELECT * FROM (SELECT 'ESPECIES', 0, '2026-01-01T00:00:00.000Z', 'migracion') AS seed
WHERE NOT EXISTS (SELECT 1 FROM catalog_versions WHERE module = 'ESPECIES');
