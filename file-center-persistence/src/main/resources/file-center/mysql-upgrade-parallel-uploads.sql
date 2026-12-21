-- Run against an existing schema before deploying parallel staged uploads. Safe to repeat.
-- MySQL 5.7/8 lack ADD COLUMN IF NOT EXISTS.
SELECT IF(COUNT(*) = 0, 'ALTER TABLE fc_upload_part ADD COLUMN storage_key VARCHAR(512)', 'SELECT 1')
INTO @fc_upload_part_change
FROM information_schema.columns
WHERE table_schema = DATABASE() AND table_name = 'fc_upload_part' AND column_name = 'storage_key';
PREPARE fc_upload_part_upgrade FROM @fc_upload_part_change;
EXECUTE fc_upload_part_upgrade;
DEALLOCATE PREPARE fc_upload_part_upgrade;

SELECT IF(COUNT(*) = 0, 'ALTER TABLE fc_file_object ADD INDEX fc_upload_object_key (provider, storage_key)', 'SELECT 1')
INTO @fc_upload_object_key_change
FROM information_schema.statistics
WHERE table_schema = DATABASE() AND table_name = 'fc_file_object' AND index_name = 'fc_upload_object_key';
PREPARE fc_upload_object_key_upgrade FROM @fc_upload_object_key_change;
EXECUTE fc_upload_object_key_upgrade;
DEALLOCATE PREPARE fc_upload_object_key_upgrade;

SELECT IF(COUNT(*) = 0, 'ALTER TABLE fc_upload_task ADD INDEX fc_upload_task_key (provider, storage_key)', 'SELECT 1')
INTO @fc_upload_task_key_change
FROM information_schema.statistics
WHERE table_schema = DATABASE() AND table_name = 'fc_upload_task' AND index_name = 'fc_upload_task_key';
PREPARE fc_upload_task_key_upgrade FROM @fc_upload_task_key_change;
EXECUTE fc_upload_task_key_upgrade;
DEALLOCATE PREPARE fc_upload_task_key_upgrade;

SELECT IF(COUNT(*) = 0, 'ALTER TABLE fc_upload_part ADD INDEX fc_upload_part_key (storage_key)', 'SELECT 1')
INTO @fc_upload_part_key_change
FROM information_schema.statistics
WHERE table_schema = DATABASE() AND table_name = 'fc_upload_part' AND index_name = 'fc_upload_part_key';
PREPARE fc_upload_part_key_upgrade FROM @fc_upload_part_key_change;
EXECUTE fc_upload_part_key_upgrade;
DEALLOCATE PREPARE fc_upload_part_key_upgrade;

SELECT IF(COUNT(*) = 0, 'ALTER TABLE fc_download_task ADD INDEX fc_download_task_key (provider, storage_key)', 'SELECT 1')
INTO @fc_download_task_key_change
FROM information_schema.statistics
WHERE table_schema = DATABASE() AND table_name = 'fc_download_task' AND index_name = 'fc_download_task_key';
PREPARE fc_download_task_key_upgrade FROM @fc_download_task_key_change;
EXECUTE fc_download_task_key_upgrade;
DEALLOCATE PREPARE fc_download_task_key_upgrade;

SELECT IF(COUNT(*) = 0, 'ALTER TABLE fc_download_item ADD INDEX fc_download_item_key (provider, storage_key)', 'SELECT 1')
INTO @fc_download_item_key_change
FROM information_schema.statistics
WHERE table_schema = DATABASE() AND table_name = 'fc_download_item' AND index_name = 'fc_download_item_key';
PREPARE fc_download_item_key_upgrade FROM @fc_download_item_key_change;
EXECUTE fc_download_item_key_upgrade;
DEALLOCATE PREPARE fc_download_item_key_upgrade;
