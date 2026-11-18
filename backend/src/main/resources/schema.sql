CREATE TABLE IF NOT EXISTS workspaces (
    id VARCHAR(80) PRIMARY KEY,
    tenant_id VARCHAR(80) NOT NULL,
    name VARCHAR(200) NOT NULL,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
    archived BOOLEAN DEFAULT FALSE NOT NULL
);

ALTER TABLE workspaces ADD COLUMN IF NOT EXISTS archived BOOLEAN DEFAULT FALSE NOT NULL;

CREATE INDEX IF NOT EXISTS idx_workspaces_tenant ON workspaces(tenant_id, created_at);

CREATE TABLE IF NOT EXISTS agent_sessions (
    id VARCHAR(80) PRIMARY KEY,
    tenant_id VARCHAR(80) NOT NULL,
    workspace_id VARCHAR(80) NOT NULL,
    title VARCHAR(240) NOT NULL,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
    archived BOOLEAN DEFAULT FALSE NOT NULL,
    FOREIGN KEY (workspace_id) REFERENCES workspaces(id)
);

ALTER TABLE agent_sessions ADD COLUMN IF NOT EXISTS archived BOOLEAN DEFAULT FALSE NOT NULL;

CREATE INDEX IF NOT EXISTS idx_sessions_scope ON agent_sessions(tenant_id, workspace_id, created_at);

CREATE TABLE IF NOT EXISTS agent_runs (
    id VARCHAR(80) PRIMARY KEY,
    tenant_id VARCHAR(80) NOT NULL,
    workspace_id VARCHAR(80) NOT NULL,
    session_id VARCHAR(80) NOT NULL,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
    FOREIGN KEY (session_id) REFERENCES agent_sessions(id)
);

CREATE INDEX IF NOT EXISTS idx_runs_scope ON agent_runs(tenant_id, session_id);

CREATE TABLE IF NOT EXISTS billing_accounts (
    tenant_id VARCHAR(80) NOT NULL,
    user_id VARCHAR(80) NOT NULL,
    available_balance_micros BIGINT DEFAULT 0 NOT NULL,
    reserved_balance_micros BIGINT DEFAULT 0 NOT NULL,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
    PRIMARY KEY (tenant_id, user_id),
    CHECK (available_balance_micros >= 0),
    CHECK (reserved_balance_micros >= 0)
);

CREATE TABLE IF NOT EXISTS billing_reservations (
    id VARCHAR(80) PRIMARY KEY,
    tenant_id VARCHAR(80) NOT NULL,
    user_id VARCHAR(80) NOT NULL,
    run_id VARCHAR(80) NOT NULL UNIQUE,
    idempotency_key VARCHAR(160) NOT NULL,
    workspace_id VARCHAR(80) NOT NULL,
    session_id VARCHAR(80) NOT NULL,
    provider VARCHAR(80) NOT NULL,
    model VARCHAR(200) NOT NULL,
    input_rate_cny_per_million DECIMAL(20, 8) NOT NULL,
    output_rate_cny_per_million DECIMAL(20, 8) NOT NULL,
    reserved_micros BIGINT NOT NULL,
    status VARCHAR(24) DEFAULT 'RESERVED' NOT NULL,
    actual_input_tokens BIGINT DEFAULT 0 NOT NULL,
    actual_output_tokens BIGINT DEFAULT 0 NOT NULL,
    actual_cost_micros BIGINT DEFAULT 0 NOT NULL,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
    settled_at TIMESTAMP,
    UNIQUE (tenant_id, user_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_billing_reservations_pending ON billing_reservations(status, created_at);
CREATE INDEX IF NOT EXISTS idx_billing_reservations_user ON billing_reservations(tenant_id, user_id, created_at);

CREATE TABLE IF NOT EXISTS billing_ledger (
    id VARCHAR(80) PRIMARY KEY,
    tenant_id VARCHAR(80) NOT NULL,
    user_id VARCHAR(80) NOT NULL,
    reservation_id VARCHAR(80),
    entry_type VARCHAR(32) NOT NULL,
    idempotency_key VARCHAR(160) NOT NULL,
    available_delta_micros BIGINT NOT NULL,
    reserved_delta_micros BIGINT NOT NULL,
    amount_micros BIGINT NOT NULL,
    details VARCHAR(1000) DEFAULT '' NOT NULL,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
    UNIQUE (tenant_id, user_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_billing_ledger_user ON billing_ledger(tenant_id, user_id, created_at);

CREATE TABLE IF NOT EXISTS usage_records (
    run_id VARCHAR(80) PRIMARY KEY,
    reservation_id VARCHAR(80) NOT NULL UNIQUE,
    tenant_id VARCHAR(80) NOT NULL,
    user_id VARCHAR(80) NOT NULL,
    workspace_id VARCHAR(80) NOT NULL,
    session_id VARCHAR(80) NOT NULL,
    provider VARCHAR(80) NOT NULL,
    model VARCHAR(200) NOT NULL,
    input_tokens BIGINT DEFAULT 0 NOT NULL,
    output_tokens BIGINT DEFAULT 0 NOT NULL,
    total_tokens BIGINT DEFAULT 0 NOT NULL,
    cost_micros BIGINT DEFAULT 0 NOT NULL,
    status VARCHAR(24) NOT NULL,
    usage_precise BOOLEAN DEFAULT TRUE NOT NULL,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_usage_records_user ON usage_records(tenant_id, user_id, created_at);

CREATE TABLE IF NOT EXISTS billing_topups (
    id VARCHAR(80) PRIMARY KEY,
    tenant_id VARCHAR(80) NOT NULL,
    user_id VARCHAR(80) NOT NULL,
    idempotency_key VARCHAR(160) NOT NULL,
    amount_fen BIGINT NOT NULL,
    status VARCHAR(24) DEFAULT 'SIMULATED' NOT NULL,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
    UNIQUE (tenant_id, user_id, idempotency_key)
);

CREATE TABLE IF NOT EXISTS app_users (
    id VARCHAR(80) PRIMARY KEY,
    tenant_id VARCHAR(80) NOT NULL,
    username VARCHAR(160) NOT NULL,
    password_hash VARCHAR(255) NOT NULL,
    roles VARCHAR(500) DEFAULT 'USER' NOT NULL,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
    UNIQUE (tenant_id, username)
);

CREATE INDEX IF NOT EXISTS idx_users_tenant ON app_users(tenant_id, username);

CREATE TABLE IF NOT EXISTS skills (
    id VARCHAR(80) PRIMARY KEY,
    tenant_id VARCHAR(80) NOT NULL,
    slug VARCHAR(120) NOT NULL,
    name VARCHAR(200) NOT NULL,
    description VARCHAR(500) NOT NULL,
    instructions CLOB NOT NULL,
    source VARCHAR(24) DEFAULT 'custom' NOT NULL,
    installed BOOLEAN DEFAULT TRUE NOT NULL,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
    UNIQUE (tenant_id, slug)
);

CREATE INDEX IF NOT EXISTS idx_skills_tenant ON skills(tenant_id, updated_at);
