INSERT INTO territorial_units (code, name, level, parent_code, active) VALUES
    ('SMFI-L001', 'Chanavayita', 'LUGAR', 'CL-TA', TRUE),
    ('SMFI-L002', 'San Marcos', 'LUGAR', 'CL-TA', TRUE),
    ('SMFI-L003', 'Los Verdes', 'LUGAR', 'CL-TA', TRUE),
    ('SMFI-L004', 'Caleta Cavancha', 'LUGAR', 'CL-TA', TRUE),
    ('SMFI-L005', 'Pisagua', 'LUGAR', 'CL-TA', TRUE),
    ('SMFI-L006', 'Caleta Buena', 'LUGAR', 'CL-TA', TRUE);

INSERT INTO catalog_versions (module, version, updated_at, updated_by) VALUES
    ('PUERTOS', 1, '2026-01-01T00:00:00.000Z', 'migracion');
