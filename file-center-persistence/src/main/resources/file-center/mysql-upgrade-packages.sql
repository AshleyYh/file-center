-- Run in the existing File Center database before deploying the updated starter.
-- MySQL 5.7/8 lack ADD COLUMN IF NOT EXISTS. Build a single ALTER for missing fields.
SELECT CONCAT_WS(',',
    IF(COUNT(CASE WHEN column_name = 'package_name' THEN 1 END) = 0, 'ADD COLUMN package_name VARCHAR(250)', NULL),
    IF(COUNT(CASE WHEN column_name = 'package_mode' THEN 1 END) = 0, 'ADD COLUMN package_mode VARCHAR(16)', NULL),
    IF(COUNT(CASE WHEN column_name = 'source_bytes' THEN 1 END) = 0, 'ADD COLUMN source_bytes BIGINT', NULL),
    IF(COUNT(CASE WHEN column_name = 'attempt_count' THEN 1 END) = 0, 'ADD COLUMN attempt_count INT NOT NULL DEFAULT 0', NULL),
    IF(EXISTS (SELECT 1 FROM information_schema.statistics WHERE table_schema = DATABASE()
               AND table_name = 'fc_download_task' AND index_name = 'fc_package_owner'),
       NULL, 'ADD INDEX fc_package_owner (project_id, owner_id, created_at, id)')
) INTO @fc_package_changes
FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'fc_download_task';
SET @fc_package_ddl = IF(@fc_package_changes = '', 'SELECT 1', CONCAT('ALTER TABLE fc_download_task ', @fc_package_changes));
PREPARE fc_package_upgrade FROM @fc_package_ddl;
EXECUTE fc_package_upgrade;
DEALLOCATE PREPARE fc_package_upgrade;

SELECT IF(COUNT(*) = 0, 'ALTER TABLE fc_download_item ADD COLUMN problem_id VARCHAR(96)', 'SELECT 1')
INTO @fc_item_change
FROM information_schema.columns
WHERE table_schema = DATABASE() AND table_name = 'fc_download_item' AND column_name = 'problem_id';
PREPARE fc_item_upgrade FROM @fc_item_change;
EXECUTE fc_item_upgrade;
DEALLOCATE PREPARE fc_item_upgrade;

-- A cleaned-up asynchronous archive retains size_bytes even after its key is removed.
UPDATE fc_download_task SET package_mode = CASE
    WHEN status = 'COMPLETED' AND storage_key IS NULL AND size_bytes = 0 THEN 'STREAM'
    ELSE 'ASYNC' END
WHERE package_mode IS NULL;
