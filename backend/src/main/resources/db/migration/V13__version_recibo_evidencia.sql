-- Conserva la versión de la inspección al aplicar la evidencia. Los recibos previos no la registraban.
ALTER TABLE sync_applied_evidence ADD COLUMN server_version INT;
