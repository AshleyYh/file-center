package com.filecenter.spring;

import com.filecenter.persistence.FileStore;

/** Guards physical deletes when a provider may return the same Key for identical content. */
final class StorageReferences {
    private StorageReferences() { }

    static boolean exists(FileStore db, String provider, String key) {
        return exists(db, provider, key, null, 0);
    }

    static boolean existsElsewhere(FileStore db, String provider, String key, String uploadId, int partNumber) {
        return exists(db, provider, key, uploadId, partNumber);
    }

    private static boolean exists(FileStore db, String provider, String key, String ignoredUploadId, int ignoredPart) {
        if (db.find("SELECT id FROM fc_file_object WHERE provider=? AND storage_key=? LIMIT 1", provider, key) != null
                || db.find("SELECT id FROM fc_upload_task WHERE provider=? AND storage_key=? LIMIT 1", provider, key) != null
                || db.find("SELECT id FROM fc_download_task WHERE provider=? AND storage_key=? LIMIT 1", provider, key) != null
                || db.find("SELECT task_id FROM fc_download_item WHERE provider=? AND storage_key=? LIMIT 1", provider, key) != null) {
            return true;
        }
        String parts = "SELECT p.upload_id FROM fc_upload_part p JOIN fc_upload_task t ON t.id=p.upload_id " +
                "WHERE t.provider=? AND p.storage_key=?";
        if (ignoredUploadId == null) {
            return db.find(parts + " LIMIT 1", provider, key) != null;
        }
        return db.find(parts + " AND NOT (p.upload_id=? AND p.part_number=?) LIMIT 1",
                provider, key, ignoredUploadId, ignoredPart) != null;
    }
}
