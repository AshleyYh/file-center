-- Execute the whole statement in the File Center schema. Existing parts keep a NULL key.
DO '
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute
                   WHERE attrelid = ''fc_upload_part''::regclass AND attname = ''storage_key'' AND NOT attisdropped) THEN
        ALTER TABLE fc_upload_part ADD COLUMN storage_key VARCHAR(512);
    END IF;

    CREATE INDEX IF NOT EXISTS fc_upload_object_key ON fc_file_object (provider, storage_key);
    CREATE INDEX IF NOT EXISTS fc_upload_task_key ON fc_upload_task (provider, storage_key);
    CREATE INDEX IF NOT EXISTS fc_upload_part_key ON fc_upload_part (storage_key);
    CREATE INDEX IF NOT EXISTS fc_download_task_key ON fc_download_task (provider, storage_key);
    CREATE INDEX IF NOT EXISTS fc_download_item_key ON fc_download_item (provider, storage_key);
END;
';
