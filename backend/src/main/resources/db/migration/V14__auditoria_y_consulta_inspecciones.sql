ALTER TABLE audit_events ADD COLUMN details_json TEXT;
CREATE INDEX ix_sync_applied_document_version ON sync_applied_operations (document_id, server_version);
