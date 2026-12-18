package com.filecenter.spring;

import com.filecenter.core.ApiException;
import com.filecenter.core.FilePermissionProvider.Action;
import com.filecenter.core.FileSupport;
import com.filecenter.core.StorageProvider;
import com.filecenter.persistence.FileStore;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionSynchronizationAdapter;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.filecenter.core.FileSupport.*;
import static com.filecenter.persistence.FileStore.*;
import static com.filecenter.spring.FileCenterSettings.Scope;

final class UploadService {
    private static final String TASK = "fc_upload_task";
    private final FileAccess access;
    private final FileCenterSettings config;
    private final FileStore db;

    UploadService(FileAccess access) {
        this.access = access;
        this.config = access.settings;
        this.db = access.db;
    }

    Map<String, Object> init(UploadRequest input) {
        String owner = access.user();
        input.validate(config);
        access.check(owner, Action.UPLOAD, input.scene, input.businessId, input.problemId);
        String requestKey = sha256(owner + "\0" + input.requestId);
        String task = id();
        String provider = access.storage.get(config.providerFor(input.scene)).id();
        long chunkSize = input.size <= config.threshold ? input.size : config.chunkSize;
        try {
            return db.tx(() -> {
                db.jdbc.update("INSERT INTO fc_upload_task(id,project_id,request_key,owner_id,scene,business_id,problem_id," +
                        "file_name,size_bytes,chunk_size,sha256,provider,status,created_at,updated_at,expires_at) " +
                        "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,'UPLOADING',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,?)",
                        task, db.project, requestKey, owner, input.scene, input.businessId, input.problemId,
                        input.fileName, input.size, chunkSize, input.sha256, provider, expires());
                Map<String, Object> row = db.row(TASK, task, false);
                if (config.instant != Scope.OFF && !input.sha256.isEmpty()) {
                    String objectId = reusable(owner, provider, input);
                    if (objectId != null) {
                        link(row, objectId, true, null);
                        row = db.row(TASK, task, false);
                    }
                }
                return view(row);
            });
        } catch (DuplicateKeyException duplicate) {
            Map<String, Object> row = db.find("SELECT * FROM fc_upload_task WHERE project_id=? AND request_key=?", db.project, requestKey);
            if (row == null) {
                throw duplicate;
            }
            access.requireOwner(row, owner);
            if (!input.scene.equals(row.get("scene")) || !input.businessId.equals(row.get("business_id"))
                    || !input.problemId.equals(row.get("problem_id")) || !input.fileName.equals(row.get("file_name"))
                    || !input.sha256.equals(text(row, "sha256")) || input.size != number(row, "size_bytes")) {
                throw new ApiException(409, "文件与原任务不一致");
            }
            if (!config.resume && "UPLOADING".equals(row.get("status")) && number(row, "confirmed_offset") > 0) {
                throw new ApiException(410, "续传已关闭，请重新选择文件");
            }
            ensureActive(row);
            return view(row);
        }
    }

    private String reusable(String actor, String provider, UploadRequest input) {
        String sql = "SELECT f.*,o.storage_key FROM fc_file f JOIN fc_file_object o ON f.object_id=o.id " +
                "WHERE f.project_id=? AND o.project_id=? AND o.provider=? AND o.sha256=? AND o.size_bytes=? " +
                "AND f.status<>'TRASH' AND o.status='READY'";
        Object[] params = {db.project, db.project, provider, input.sha256, input.size};
        if (config.instant == Scope.USER) {
            sql += " AND f.owner_id=?";
            params = new Object[]{db.project, db.project, provider, input.sha256, input.size, actor};
        }
        List<Map<String, Object>> matches = db.jdbc.queryForList(sql + " ORDER BY f.created_at DESC LIMIT 50", params);
        for (Map<String, Object> match : matches) {
            if (!extension(input.fileName).equals(extension(text(match, "file_name")))) {
                continue;
            }
            boolean own = actor.equals(match.get("owner_id"));
            if ("UNBOUND".equals(match.get("status")) && !own) {
                continue;
            }
            if (config.instant != Scope.PROJECT && config.permissions && !access.policy.allowed(actor, Action.REUSE,
                    text(match, "scene"), text(match, "business_id"), text(match, "problem_id"))) {
                continue;
            }
            Map<String, Object> source = db.row("fc_file", text(match, "id"), true);
            if (!match.get("status").equals(source.get("status"))) {
                continue;
            }
            long storedSize;
            try {
                storedSize = access.storage.get(provider).size(text(match, "storage_key"));
            } catch (ApiException missing) {
                if (missing.getStatus() == 404) {
                    continue;
                }
                throw missing;
            }
            if (storedSize == input.size) {
                return text(source, "object_id");
            }
        }
        return null;
    }

    private Timestamp expires() {
        return Timestamp.from(Instant.now().plus(config.uploadTtl));
    }

    private void ensureActive(Map<String, Object> task) {
        if ("UPLOADING".equals(task.get("status")) && db.find("SELECT id FROM fc_upload_task WHERE id=? AND expires_at<=CURRENT_TIMESTAMP", task.get("id")) != null) {
            throw new ApiException(410, "上传任务已过期");
        }
    }

    private Map<String, Object> view(Map<String, Object> task) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("uploadId", task.get("id"));
        result.put("status", task.get("status"));
        result.put("chunkSize", task.get("chunk_size"));
        result.put("confirmedOffset", task.get("confirmed_offset"));
        result.put("error", task.get("error"));
        if ("COMPLETED".equals(task.get("status"))) {
            Map<String, Object> file = db.row("fc_file", text(task, "file_id"), false);
            if ("TRASH".equals(file.get("status"))) {
                throw new ApiException(410, "附件已回收，请重新上传");
            }
            result.put("file", fileInfo(file));
        }
        return result;
    }

    static Map<String, Object> fileInfo(Map<String, Object> file) {
        Map<String, Object> dto = new LinkedHashMap<>();
        String name = text(file, "file_name");
        dto.put("fileId", file.get("id"));
        dto.put("fileName", name);
        dto.put("size", number(file, "size_bytes"));
        dto.put("extension", extension(name));
        dto.put("attFileId", file.get("id"));
        dto.put("attAddr", "fc:" + file.get("id"));
        dto.put("attName", name);
        dto.put("type", extension(name));
        dto.put("fileSize", String.valueOf(number(file, "size_bytes") / 1024.0));
        return dto;
    }

    Map<String, Object> status(String id) {
        String actor = access.user();
        Map<String, Object> task = db.row(TASK, id, false);
        access.checkTask(task, actor, Action.UPLOAD);
        ensureActive(task);
        return view(task);
    }

    Map<String, Object> part(String taskId, int part, MultipartFile file, String checksum) {
        String owner = access.user();
        Map<String, Object> current = db.row(TASK, taskId, false);
        access.checkTask(current, owner, Action.UPLOAD);
        if (part <= 0 || file == null || file.isEmpty()) {
            throw new ApiException(400, "分片号或文件内容无效");
        }
        if (file.getSize() > number(current, "chunk_size")) {
            throw new ApiException(422, "分片大小错误");
        }
        String hash = hashPart(file);
        if (checksum != null && !checksum.isEmpty() && !checksum.equalsIgnoreCase(hash)) {
            throw new ApiException(422, "分片校验失败");
        }
        // Lock only one task while committing one bounded write. All nodes see the same offset.
        return db.tx(() -> {
            Map<String, Object> task = db.row(TASK, taskId, true);
            ensureActive(task);
            long total = number(task, "size_bytes");
            long chunk = number(task, "chunk_size");
            long confirmed = number(task, "confirmed_offset");
            if (part > 1 + (total - 1) / chunk) {
                throw new ApiException(400, "分片号超出范围");
            }
            long offset = (part - 1L) * chunk;
            if (file.getSize() != Math.min(chunk, total - offset)) {
                throw new ApiException(422, "分片大小错误");
            }
            if (offset < confirmed) {
                Map<String, Object> previous = db.find("SELECT sha256 FROM fc_upload_part WHERE upload_id=? AND part_number=?", taskId, part);
                if (previous == null || !hash.equals(previous.get("sha256"))) {
                    throw new ApiException(409, "重复分片的内容不一致");
                }
                return view(task);
            }
            if (offset != confirmed || !"UPLOADING".equals(task.get("status"))) {
                throw new ApiException(409, "请查询上传进度后继续");
            }
            StorageProvider storage = access.storage.get(text(task, "provider"));
            String key = text(task, "storage_key");
            try (InputStream stream = file.getInputStream()) {
                if (offset == 0) {
                    key = storage.begin(stream, file.getSize(), extension(text(task, "file_name")));
                    discardOnRollback(storage, key);
                } else {
                    storage.write(key, offset, stream, file.getSize());
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            db.jdbc.update("INSERT INTO fc_upload_part(upload_id,part_number,size_bytes,sha256,created_at) " +
                    "VALUES(?,?,?,?,CURRENT_TIMESTAMP)", taskId, part, file.getSize(), hash);
            db.jdbc.update("UPDATE fc_upload_task SET storage_key=?,confirmed_offset=?,updated_at=CURRENT_TIMESTAMP,expires_at=? WHERE id=?",
                    key, offset + file.getSize(), expires(), taskId);
            return view(db.row(TASK, taskId, false));
        });
    }

    private static String hashPart(MultipartFile file) {
        MessageDigest hash = FileSupport.digest();
        try (DigestInputStream in = new DigestInputStream(file.getInputStream(), hash)) {
            byte[] buffer = new byte[64 * 1024];
            long length = 0;
            int count;
            while ((count = in.read(buffer)) != -1) {
                length += count;
            }
            if (length != file.getSize()) {
                throw new ApiException(422, "分片读取不完整");
            }
            return hex(hash.digest());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static void discardOnRollback(StorageProvider provider, String key) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronizationAdapter() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_ROLLED_BACK) {
                    provider.delete(key);
                }
            }
        });
    }

    Map<String, Object> complete(String taskId) {
        String actor = access.user();
        access.checkTask(db.row(TASK, taskId, false), actor, Action.UPLOAD);
        return db.tx(() -> {
            Map<String, Object> task = db.row(TASK, taskId, true);
            ensureActive(task);
            if (!"UPLOADING".equals(task.get("status"))) {
                return view(task);
            }
            if (number(task, "confirmed_offset") != number(task, "size_bytes")) {
                throw new ApiException(409, "文件仍有分片未上传");
            }
            db.jdbc.update("UPDATE fc_upload_task SET status='VERIFYING',updated_at=CURRENT_TIMESTAMP WHERE id=?", taskId);
            return view(db.row(TASK, taskId, false));
        });
    }

    void cancel(String taskId, boolean admin) {
        String actor = admin ? access.admin(false) : access.user();
        db.tx(() -> {
            Map<String, Object> task = db.row(TASK, taskId, true);
            if (!admin) {
                access.requireOwner(task, actor);
            }
            int changed = db.jdbc.update("UPDATE fc_upload_task SET status='CANCELLED',updated_at=CURRENT_TIMESTAMP " +
                    "WHERE id=? AND status IN ('UPLOADING','VERIFYING')", taskId);
            if (changed > 0) {
                db.log(actor, "CANCEL_UPLOAD", taskId, null);
            }
            return null;
        });
    }

    void verify(String taskId, String lease) throws IOException {
        Map<String, Object> task = db.row(TASK, taskId, false);
        StorageProvider storage = access.storage.get(text(task, "provider"));
        String key = text(task, "storage_key");
        long size = number(task, "size_bytes");
        if (size != storage.size(key)) {
            throw new ApiException(422, "存储文件长度不符");
        }
        List<Map<String, Object>> parts = db.jdbc.queryForList("SELECT sha256,size_bytes FROM fc_upload_part WHERE upload_id=? ORDER BY part_number", taskId);
        PartVerifier verifier = new PartVerifier(parts);
        storage.readTo(key, 0, size, verifier);
        String actual = verifier.finish();
        if (!text(task, "sha256").isEmpty() && !actual.equals(task.get("sha256"))) {
            throw new ApiException(422, "文件完整性校验失败");
        }
        db.tx(() -> {
            Map<String, Object> locked = db.row(TASK, taskId, true);
            if (lease.equals(locked.get("lease_token")) && "VERIFYING".equals(locked.get("status"))) {
                publish(locked, actual);
            }
            return null;
        });
    }

    private void publish(Map<String, Object> task, String hash) {
        String provider = text(task, "provider");
        String scope = config.dedup == Scope.USER ? text(task, "owner_id") : "*";
        String index = config.dedup == Scope.OFF ? id() : sha256(provider + ":" + hash + ":" + task.get("size_bytes") + ":" + scope);
        String candidate = id();
        String objectId = candidate;
        String duplicateKey = null;
        try {
            db.nested(() -> db.jdbc.update("INSERT INTO fc_file_object(id,project_id,provider,storage_key,size_bytes,sha256,dedup_key,status,created_at) " +
                            "VALUES(?,?,?,?,?,?,?,'READY',CURRENT_TIMESTAMP)", candidate, db.project, provider,
                    task.get("storage_key"), task.get("size_bytes"), hash, index));
        } catch (DuplicateKeyException duplicate) {
            Map<String, Object> existing = db.find("SELECT * FROM fc_file_object WHERE project_id=? AND dedup_key=? FOR UPDATE", db.project, index);
            if (existing == null || !"READY".equals(existing.get("status"))) {
                throw duplicate;
            }
            objectId = text(existing, "id");
            String existingKey = text(existing, "storage_key");
            String uploadedKey = text(task, "storage_key");
            StorageProvider storage = access.storage.get(provider);
            boolean reusable = false;
            try {
                reusable = storage.size(existingKey) == number(task, "size_bytes");
            } catch (ApiException missing) {
                if (missing.getStatus() != 404) {
                    throw missing;
                }
            }
            if (!reusable) {
                // The freshly verified object repairs every reference to a missing or truncated copy.
                db.jdbc.update("UPDATE fc_file_object SET storage_key=? WHERE id=? AND project_id=? AND status='READY'",
                        uploadedKey, objectId, db.project);
                existingKey = uploadedKey;
            }
            duplicateKey = uploadedKey.equals(existingKey) ? null : uploadedKey;
        }
        link(task, objectId, false, duplicateKey);
    }

    private void link(Map<String, Object> task, String objectId, boolean instant, String leftover) {
        String fileId = id();
        db.jdbc.update("INSERT INTO fc_file(id,project_id,object_id,owner_id,scene,business_id,problem_id,file_name,size_bytes," +
                        "status,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,'UNBOUND',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                fileId, db.project, objectId, task.get("owner_id"), task.get("scene"), task.get("business_id"),
                task.get("problem_id"), task.get("file_name"), task.get("size_bytes"));
        // Only a redundant, fully uploaded physical copy stays on the task for retryable cleanup.
        db.jdbc.update("UPDATE fc_upload_task SET status='COMPLETED',file_id=?,storage_key=?,instant_hit=?," +
                        "confirmed_offset=size_bytes,error=NULL,updated_at=CURRENT_TIMESTAMP,lease_token=NULL,lease_until=NULL WHERE id=?",
                fileId, leftover, instant ? 1 : 0, task.get("id"));
        db.log(text(task, "owner_id"), "UPLOAD", fileId, text(task, "file_name"));
    }
}
