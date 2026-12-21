package com.filecenter.spring;

import com.filecenter.core.ApiException;
import com.filecenter.core.FilePermissionProvider.Action;
import com.filecenter.persistence.FileStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import static com.filecenter.core.FileSupport.fileId;
import static com.filecenter.persistence.FileStore.text;

final class Lifecycle {
    private static final Logger log = LoggerFactory.getLogger(Lifecycle.class);
    private final FileAccess access;
    private final FileStore db;
    private final FileCenterSettings settings;

    Lifecycle(FileAccess access) {
        this.access = access;
        this.db = access.db;
        this.settings = access.settings;
    }

    boolean enabled() { return settings.cleanup; }

    void sync(String scene, String business, String problem, Collection<String> before, Collection<String> after) {
        String actor = access.user();
        access.check(actor, Action.BIND, scene, business, problem);
        db.tx(() -> {
            for (String ref : after) {
                if (ref != null && ref.startsWith("fc:")) {
                    String id = fileId(ref);
                    Map<String, Object> file = db.row("fc_file", id, true);
                    access.checkContext(file, scene, business, problem);
                    if ("UNBOUND".equals(file.get("status"))) {
                        access.requireOwner(file, actor);
                        setStatus(id, "BOUND");
                        db.log(actor, "BIND", id, business);
                    }
                }
            }
            for (String ref : before) {
                if (ref != null && ref.startsWith("fc:") && !after.contains(ref)) {
                    String id = fileId(ref);
                    Map<String, Object> file = db.row("fc_file", id, true);
                    access.checkContext(file, scene, business, problem);
                    if (!referenced(id)) {
                        setStatus(id, "TRASH");
                        db.log(actor, "UNBIND", id, business);
                    }
                }
            }
            return null;
        });
    }

    private boolean referenced(String id) {
        return access.policy != null && access.policy.isReferenced(id);
    }

    private void setStatus(String id, String status) {
        db.jdbc.update("UPDATE fc_file SET status=?,updated_at=CURRENT_TIMESTAMP WHERE id=? AND project_id=?", status, id, db.project);
    }

    void manage(String id, boolean restore) {
        String actor = access.admin(false);
        db.tx(() -> {
            Map<String, Object> row = db.row("fc_file", id, true);
            if (restore) {
                if (!"TRASH".equals(row.get("status"))) {
                    throw new ApiException(409, "文件未在回收站");
                }
                setStatus(id, "UNBOUND");
            } else {
                if (!"UNBOUND".equals(row.get("status")) || referenced(id)) {
                    throw new ApiException(409, "仅未被引用的文件可移入回收站");
                }
                setStatus(id, "TRASH");
            }
            db.log(actor, restore ? "RESTORE" : "TRASH", id, null);
            return null;
        });
    }

    void cleanup() {
        db.jdbc.update("UPDATE fc_upload_task SET status='CANCELLED',updated_at=CURRENT_TIMESTAMP WHERE project_id=? " +
                "AND status='UPLOADING' AND expires_at<CURRENT_TIMESTAMP", db.project);
        clearCopies("fc_upload_task", "status IN ('COMPLETED','FAILED','CANCELLED')");
        clearStagedParts();
        clearCopies("fc_download_task", "status IN ('COMPLETED','EXPIRED') AND expires_at<=CURRENT_TIMESTAMP");
        expireFiles("UNBOUND", Timestamp.from(Instant.now().minus(settings.unboundTtl)));
        expireFiles("TRASH", Timestamp.from(Instant.now().minus(settings.trashTtl)));
        List<String> objects = db.jdbc.queryForList("SELECT id FROM fc_file_object WHERE project_id=? AND status='DELETING' LIMIT 100",
                String.class, db.project);
        for (String id : objects) {
            discard("fc_file_object", id, true);
        }
        Timestamp cutoff = Timestamp.from(Instant.now().minus(settings.historyTtl));
        db.jdbc.update("DELETE FROM fc_upload_task WHERE project_id=? AND status IN ('CANCELLED','COMPLETED','FAILED') " +
                "AND storage_key IS NULL AND updated_at<? AND expires_at<CURRENT_TIMESTAMP " +
                "AND NOT EXISTS (SELECT 1 FROM fc_upload_part p WHERE p.upload_id=fc_upload_task.id " +
                "AND p.storage_key IS NOT NULL)", db.project, cutoff);
        db.jdbc.update("DELETE FROM fc_download_task WHERE project_id=? AND status IN ('CANCELLED','COMPLETED','FAILED','EXPIRED') " +
                "AND storage_key IS NULL AND updated_at<? AND expires_at<CURRENT_TIMESTAMP", db.project, cutoff);
        db.jdbc.update("DELETE FROM fc_operation_log WHERE project_id=? AND created_at<?", db.project, cutoff);
    }

    private void clearCopies(String table, String condition) {
        List<String> ids = db.jdbc.queryForList("SELECT id FROM " + table + " WHERE project_id=? AND storage_key IS NOT NULL AND " +
                condition + " LIMIT 100", String.class, db.project);
        for (String id : ids) {
            discard(table, id, false);
        }
    }

    private void clearStagedParts() {
        List<Map<String, Object>> parts = db.jdbc.queryForList(
                "SELECT p.upload_id,p.part_number FROM fc_upload_part p JOIN fc_upload_task t ON t.id=p.upload_id " +
                        "WHERE t.project_id=? AND t.status IN ('COMPLETED','FAILED','CANCELLED') " +
                        "AND p.storage_key IS NOT NULL ORDER BY p.upload_id,p.part_number LIMIT 100", db.project);
        for (Map<String, Object> part : parts) {
            discardStagedPart(text(part, "upload_id"), ((Number) part.get("part_number")).intValue());
        }
    }

    private void discardStagedPart(String uploadId, int partNumber) {
        try {
            db.tx(() -> {
                Map<String, Object> task = db.find("SELECT provider FROM fc_upload_task WHERE project_id=? AND id=? " +
                        "AND status IN ('COMPLETED','FAILED','CANCELLED') FOR UPDATE", db.project, uploadId);
                if (task == null) {
                    return null;
                }
                Map<String, Object> part = db.find("SELECT storage_key FROM fc_upload_part " +
                        "WHERE upload_id=? AND part_number=? FOR UPDATE", uploadId, partNumber);
                if (part == null || part.get("storage_key") == null) {
                    return null;
                }
                String key = text(part, "storage_key");
                String provider = text(task, "provider");
                if (!StorageReferences.existsElsewhere(db, provider, key, uploadId, partNumber)) {
                    access.storage.get(provider).delete(key);
                }
                db.jdbc.update("UPDATE fc_upload_part SET storage_key=NULL WHERE upload_id=? AND part_number=? AND storage_key=?",
                        uploadId, partNumber, key);
                return null;
            });
        } catch (RuntimeException e) {
            log.warn("Retry staged upload cleanup on next pass, uploadId={}, part={}", uploadId, partNumber, e);
        }
    }

    private void discard(String table, String id, boolean object) {
        try {
            db.tx(() -> {
                Map<String, Object> row = db.find("SELECT * FROM " + table + " WHERE id=? AND project_id=? FOR UPDATE", id, db.project);
                if (row != null && row.get("storage_key") != null) {
                    access.storage.get(text(row, "provider")).delete(text(row, "storage_key"));
                    if (object) {
                        db.jdbc.update("DELETE FROM fc_file_object WHERE id=? AND status='DELETING'", id);
                    } else {
                        db.jdbc.update("UPDATE " + table + " SET storage_key=NULL WHERE id=?", id);
                    }
                }
                return null;
            });
        } catch (RuntimeException e) {
            log.warn("Retry file cleanup on next pass, id={}", id, e);
        }
    }

    private void expireFiles(String status, Timestamp cutoff) {
        List<String> files = db.jdbc.queryForList("SELECT id FROM fc_file WHERE project_id=? AND status=? AND updated_at<? LIMIT 100",
                String.class, db.project, status, cutoff);
        for (String id : files) {
            db.tx(() -> {
                Map<String, Object> row = db.find("SELECT object_id FROM fc_file WHERE id=? AND project_id=? AND status=? " +
                        "AND updated_at<? FOR UPDATE", id, db.project, status, cutoff);
                if (row == null || referenced(id)) {
                    return null;
                }
                if ("UNBOUND".equals(status)) {
                    setStatus(id, "TRASH");
                } else {
                    String objectId = text(row, "object_id");
                    db.row("fc_file_object", objectId, true);
                    db.jdbc.update("DELETE FROM fc_file WHERE id=?", id);
                    if (db.find("SELECT id FROM fc_file WHERE object_id=? LIMIT 1 FOR UPDATE", objectId) == null) {
                        db.jdbc.update("UPDATE fc_file_object SET status='DELETING',dedup_key=id WHERE id=?", objectId);
                    }
                }
                return null;
            });
        }
    }
}
