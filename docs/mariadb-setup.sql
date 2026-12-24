
CREATE DATABASE IF NOT EXISTS smfi_v2 CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE USER IF NOT EXISTS 'smfi_app'@'localhost' IDENTIFIED BY 'cambia-esta-clave-app';
GRANT SELECT, INSERT, UPDATE, DELETE ON smfi_v2.* TO 'smfi_app'@'localhost';

CREATE USER IF NOT EXISTS 'smfi_migrator'@'localhost' IDENTIFIED BY 'cambia-esta-clave-migrador';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, DROP, INDEX, REFERENCES ON smfi_v2.* TO 'smfi_migrator'@'localhost';

FLUSH PRIVILEGES;
