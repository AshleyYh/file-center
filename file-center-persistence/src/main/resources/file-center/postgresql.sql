-- PostgreSQL / Vastbase. Apply on the same schema as the host application.
CREATE TABLE IF NOT EXISTS fc_file_object (
    id VARCHAR(32) PRIMARY KEY,
    project_id VARCHAR(48) NOT NULL,
    provider VARCHAR(64) NOT NULL,
    storage_key VARCHAR(512) NOT NULL,
    size_bytes BIGINT NOT NULL,
    sha256 CHAR(64) NOT NULL,
    dedup_key CHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    UNIQUE (project_id, dedup_key)
);
CREATE INDEX IF NOT EXISTS fc_content ON fc_file_object (project_id, provider, sha256, size_bytes);
CREATE INDEX IF NOT EXISTS fc_upload_object_key ON fc_file_object (provider, storage_key);

CREATE TABLE IF NOT EXISTS fc_file (
    id VARCHAR(32) PRIMARY KEY,
    project_id VARCHAR(48) NOT NULL,
    object_id VARCHAR(32) NOT NULL,
    owner_id VARCHAR(96) NOT NULL,
    scene VARCHAR(48) NOT NULL,
    business_id VARCHAR(96) NOT NULL,
    problem_id VARCHAR(96) NOT NULL,
    file_name VARCHAR(255) NOT NULL,
    size_bytes BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    FOREIGN KEY (object_id) REFERENCES fc_file_object(id)
);
CREATE INDEX IF NOT EXISTS fc_file_owner ON fc_file (project_id, owner_id, status);
CREATE INDEX IF NOT EXISTS fc_file_ttl ON fc_file (project_id, status, updated_at);

CREATE TABLE IF NOT EXISTS fc_upload_task (
    id VARCHAR(32) PRIMARY KEY,
    project_id VARCHAR(48) NOT NULL,
    request_key CHAR(64) NOT NULL,
    owner_id VARCHAR(96) NOT NULL,
    scene VARCHAR(48) NOT NULL,
    business_id VARCHAR(96) NOT NULL,
    problem_id VARCHAR(96) NOT NULL,
    file_name VARCHAR(255) NOT NULL,
    size_bytes BIGINT NOT NULL,
    chunk_size BIGINT NOT NULL,
    confirmed_offset BIGINT NOT NULL DEFAULT 0,
    sha256 VARCHAR(64),
    provider VARCHAR(64) NOT NULL,
    storage_key VARCHAR(512),
    status VARCHAR(16) NOT NULL,
    file_id VARCHAR(32),
    instant_hit SMALLINT NOT NULL DEFAULT 0,
    error VARCHAR(256),
    lease_token VARCHAR(32),
    lease_until TIMESTAMP,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    expires_at TIMESTAMP NOT NULL,
    UNIQUE (project_id, request_key)
);
CREATE INDEX IF NOT EXISTS fc_upload_scan ON fc_upload_task (project_id, status, lease_until);
CREATE INDEX IF NOT EXISTS fc_upload_expiry ON fc_upload_task (project_id, expires_at);
CREATE INDEX IF NOT EXISTS fc_upload_task_key ON fc_upload_task (provider, storage_key);

CREATE TABLE IF NOT EXISTS fc_upload_part (
    upload_id VARCHAR(32) NOT NULL,
    part_number INT NOT NULL,
    size_bytes BIGINT NOT NULL,
    sha256 CHAR(64) NOT NULL,
    storage_key VARCHAR(512),
    created_at TIMESTAMP NOT NULL,
    PRIMARY KEY (upload_id, part_number),
    FOREIGN KEY (upload_id) REFERENCES fc_upload_task(id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS fc_upload_part_key ON fc_upload_part (storage_key);

CREATE TABLE IF NOT EXISTS fc_download_task (
    id VARCHAR(32) PRIMARY KEY,
    project_id VARCHAR(48) NOT NULL,
    owner_id VARCHAR(96) NOT NULL,
    scene VARCHAR(48) NOT NULL,
    business_id VARCHAR(96) NOT NULL,
    package_name VARCHAR(250),
    package_mode VARCHAR(16),
    source_bytes BIGINT,
    attempt_count INT NOT NULL DEFAULT 0,
    status VARCHAR(16) NOT NULL,
    total INT NOT NULL,
    processed INT NOT NULL DEFAULT 0,
    size_bytes BIGINT NOT NULL DEFAULT 0,
    provider VARCHAR(64) NOT NULL,
    storage_key VARCHAR(512),
    error VARCHAR(256),
    lease_token VARCHAR(32),
    lease_until TIMESTAMP,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    expires_at TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS fc_package_scan ON fc_download_task (project_id, status, lease_until);
CREATE INDEX IF NOT EXISTS fc_package_owner ON fc_download_task (project_id, owner_id, created_at, id);
CREATE INDEX IF NOT EXISTS fc_package_expiry ON fc_download_task (project_id, expires_at);
CREATE INDEX IF NOT EXISTS fc_download_task_key ON fc_download_task (provider, storage_key);

CREATE TABLE IF NOT EXISTS fc_download_item (
    task_id VARCHAR(32) NOT NULL,
    item_number INT NOT NULL,
    problem_id VARCHAR(96),
    reference VARCHAR(512) NOT NULL,
    file_name VARCHAR(255) NOT NULL,
    provider VARCHAR(64) NOT NULL,
    storage_key VARCHAR(512) NOT NULL,
    size_bytes BIGINT NOT NULL,
    PRIMARY KEY (task_id, item_number),
    FOREIGN KEY (task_id) REFERENCES fc_download_task(id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS fc_download_item_key ON fc_download_item (provider, storage_key);

CREATE TABLE IF NOT EXISTS fc_operation_log (
    id VARCHAR(32) PRIMARY KEY,
    project_id VARCHAR(48) NOT NULL,
    owner_id VARCHAR(96) NOT NULL,
    action VARCHAR(32) NOT NULL,
    target_id VARCHAR(96) NOT NULL,
    detail VARCHAR(255),
    created_at TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS fc_log_time ON fc_operation_log (project_id, created_at);
