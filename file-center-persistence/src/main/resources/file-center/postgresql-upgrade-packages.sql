-- Execute the whole statement in the File Center schema. A quoted body also works
-- with SQL clients that split dollar-quoted blocks at embedded semicolons.
-- An expired asynchronous archive retains size_bytes after its key is removed.
DO '
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute
                   WHERE attrelid = ''fc_download_task''::regclass AND attname = ''package_name'' AND NOT attisdropped) THEN
        ALTER TABLE fc_download_task ADD COLUMN package_name VARCHAR(250);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute
                   WHERE attrelid = ''fc_download_task''::regclass AND attname = ''package_mode'' AND NOT attisdropped) THEN
        ALTER TABLE fc_download_task ADD COLUMN package_mode VARCHAR(16);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute
                   WHERE attrelid = ''fc_download_task''::regclass AND attname = ''source_bytes'' AND NOT attisdropped) THEN
        ALTER TABLE fc_download_task ADD COLUMN source_bytes BIGINT;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute
                   WHERE attrelid = ''fc_download_task''::regclass AND attname = ''attempt_count'' AND NOT attisdropped) THEN
        ALTER TABLE fc_download_task ADD COLUMN attempt_count INT NOT NULL DEFAULT 0;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute
                   WHERE attrelid = ''fc_download_item''::regclass AND attname = ''problem_id'' AND NOT attisdropped) THEN
        ALTER TABLE fc_download_item ADD COLUMN problem_id VARCHAR(96);
    END IF;

    CREATE INDEX IF NOT EXISTS fc_package_owner ON fc_download_task (project_id, owner_id, created_at, id);

    UPDATE fc_download_task SET package_mode = CASE
        WHEN status = ''COMPLETED'' AND storage_key IS NULL AND size_bytes = 0 THEN ''STREAM''
        ELSE ''ASYNC'' END
    WHERE package_mode IS NULL;
END;
';
