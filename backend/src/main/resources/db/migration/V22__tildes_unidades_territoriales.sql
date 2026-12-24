UPDATE territorial_units SET name = 'Tarapacá' WHERE code = 'CL-TA' AND name = 'Tarapaca';
UPDATE territorial_units SET name = 'Valparaíso' WHERE code = 'CL-VS' AND name = 'Valparaiso';
UPDATE territorial_units SET name = 'Ñuble' WHERE code = 'CL-NB' AND name = 'Nuble';
UPDATE territorial_units SET name = 'Biobío' WHERE code = 'CL-BI' AND name = 'Biobio';
UPDATE territorial_units SET name = 'La Araucanía' WHERE code = 'CL-AR' AND name = 'La Araucania';
UPDATE territorial_units SET name = 'Los Ríos' WHERE code = 'CL-LR' AND name = 'Los Rios';
UPDATE territorial_units SET name = 'Aysén del General Carlos Ibáñez del Campo' WHERE code = 'CL-AI' AND name = 'Aysen del General Carlos Ibanez del Campo';
UPDATE territorial_units SET name = 'Magallanes y de la Antártica Chilena' WHERE code = 'CL-MA' AND name = 'Magallanes y de la Antartica Chilena';
UPDATE catalog_versions SET version = version + 1, updated_at = '2026-12-01T00:00:00Z', updated_by = 'migracion' WHERE module = 'UNIDADES_TERRITORIALES';
