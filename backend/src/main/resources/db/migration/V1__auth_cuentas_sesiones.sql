-- Migración inicial del backend SMFI v2 (entrega A: cuentas, roles, sesiones, Serna Pass y auditoría).
-- SQL portable: se ejecuta igual en MariaDB y en H2 en modo MySQL (usado solo en pruebas).

CREATE TABLE users (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    username        VARCHAR(50)  NOT NULL,
    full_name       VARCHAR(120) NOT NULL,
    password_hash   VARCHAR(255) NOT NULL,
    role            VARCHAR(20)  NOT NULL,
    enabled         BOOLEAN      NOT NULL DEFAULT TRUE,
    failed_attempts INT          NOT NULL DEFAULT 0,
    locked_until    VARCHAR(30),
    created_at      VARCHAR(30)  NOT NULL,
    updated_at      VARCHAR(30),
    CONSTRAINT uq_users_username UNIQUE (username)
);

CREATE TABLE sessions (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id         BIGINT       NOT NULL,
    token_hash      VARCHAR(64)  NOT NULL,
    device_id       VARCHAR(64)  NOT NULL,
    app_version     VARCHAR(20)  NOT NULL DEFAULT '',
    created_at      VARCHAR(30)  NOT NULL,
    expires_at      VARCHAR(30)  NOT NULL,
    absolute_expires_at VARCHAR(30) NOT NULL,
    last_renewed_at VARCHAR(30)  NOT NULL,
    remember_me     BOOLEAN      NOT NULL DEFAULT FALSE,
    revoked         BOOLEAN      NOT NULL DEFAULT FALSE,
    revoked_reason  VARCHAR(120),
    CONSTRAINT uq_sessions_token UNIQUE (token_hash),
    CONSTRAINT fk_sessions_user FOREIGN KEY (user_id) REFERENCES users (id)
);

CREATE TABLE serna_pass (
    id                 BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id            BIGINT       NOT NULL,
    code_hash          VARCHAR(255) NOT NULL,
    enabled            BOOLEAN      NOT NULL DEFAULT TRUE,
    failed_attempts    INT          NOT NULL DEFAULT 0,
    locked_until       VARCHAR(30),
    previous_code_hash VARCHAR(255),
    reuse_blocked_until VARCHAR(30),
    created_at         VARCHAR(30)  NOT NULL,
    updated_at         VARCHAR(30),
    CONSTRAINT uq_serna_pass_user UNIQUE (user_id),
    CONSTRAINT fk_serna_pass_user FOREIGN KEY (user_id) REFERENCES users (id)
);

CREATE TABLE audit_events (
    id          BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id     VARCHAR(50)  NOT NULL,
    role        VARCHAR(20)  NOT NULL,
    action      VARCHAR(50)  NOT NULL,
    module      VARCHAR(50)  NOT NULL,
    object_ref  VARCHAR(100),
    result      VARCHAR(20)  NOT NULL,
    origin      VARCHAR(20)  NOT NULL DEFAULT 'ONLINE',
    device_id   VARCHAR(64)  NOT NULL,
    app_version VARCHAR(20)  NOT NULL DEFAULT '',
    hash        VARCHAR(64)  NOT NULL,
    prev_hash   VARCHAR(64)  NOT NULL,
    created_at  VARCHAR(30)  NOT NULL
);

CREATE INDEX ix_sessions_user ON sessions (user_id);
CREATE INDEX ix_audit_user ON audit_events (user_id);
