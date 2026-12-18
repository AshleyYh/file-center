package com.filecenter.spring;

import com.filecenter.core.ApiException;
import com.filecenter.core.Attachment;
import com.filecenter.core.FilePermissionProvider.Action;
import com.filecenter.core.StorageProvider;
import com.filecenter.core.StoredFile;
import com.filecenter.persistence.FileStore;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static com.filecenter.core.FileSupport.*;
import static com.filecenter.persistence.FileStore.*;

final class PackageService {
    static final String TASK = "fc_download_task";
    private final FileAccess access;
    private final FileStore db;
    private final ContentService content;

    PackageService(FileAccess access, ContentService content) {
        this.access = access;
        this.db = access.db;
        this.content = content;
    }

    Map<String, Object> create(String scene, String business) {
        String actor = access.user();
        access.check(actor, Action.PACKAGE, scene, business, "");
        if (access.policy == null) {
            throw new ApiException(400, "该业务未配置打包清单");
        }
        List<Attachment> attachments = access.policy.attachments(scene, business);
        if (attachments.isEmpty()) {
            throw new ApiException(404, "没有可下载的附件");
        }
        String taskId = id();
        List<Object[]> items = new ArrayList<>();
        long totalBytes = 0;
        boolean unknownSize = false;
        for (Attachment attachment : attachments) {
            String reference = attachment.reference;
            if (reference == null || reference.isEmpty()) {
                throw new ApiException(422, "附件缺少文件地址，请核对案件材料");
            }
            StoredFile file = access.resolve(actor, scene, business, attachment.problemId, reference, Action.DOWNLOAD);
            long size = -1;
            if (reference.startsWith("fc:")) {
                size = number(db.row("fc_file", fileId(reference), false), "size_bytes");
                totalBytes += size;
            } else {
                unknownSize = true;
            }
            items.add(new Object[]{taskId, items.size() + 1, reference, safeName(attachment.name), file.provider, file.key, size});
        }
        boolean async = access.settings.asyncZip && (unknownSize || totalBytes >= access.settings.zipThreshold || items.size() > 50);
        String provider = access.storage.get(access.settings.providerFor(scene)).id();
        return db.tx(() -> {
            db.jdbc.update("INSERT INTO fc_download_task(id,project_id,owner_id,scene,business_id,status,total,processed," +
                            "provider,created_at,updated_at,expires_at) VALUES(?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,?)",
                    taskId, db.project, actor, scene, business, async ? "PENDING" : "COMPLETED", items.size(),
                    async ? 0 : items.size(), provider, Timestamp.from(Instant.now().plus(access.settings.packageTtl)));
            db.jdbc.batchUpdate("INSERT INTO fc_download_item(task_id,item_number,reference,file_name,provider,storage_key,size_bytes) " +
                    "VALUES(?,?,?,?,?,?,?)", items);
            db.log(actor, "PACKAGE", taskId, business);
            return view(db.row(TASK, taskId, false));
        });
    }

    private Map<String, Object> view(Map<String, Object> task) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("taskId", task.get("id"));
        result.put("status", task.get("status"));
        result.put("processed", task.get("processed"));
        result.put("total", task.get("total"));
        result.put("error", task.get("error"));
        return result;
    }

    Map<String, Object> status(String taskId) {
        String actor = access.user();
        Map<String, Object> task = db.row(TASK, taskId, false);
        access.checkTask(task, actor, Action.PACKAGE);
        return view(task);
    }

    void cancel(String taskId, boolean admin) {
        String actor = admin ? access.admin(false) : access.user();
        Map<String, Object> task = db.row(TASK, taskId, false);
        if (!admin) {
            access.requireOwner(task, actor);
        }
        db.tx(() -> {
            if (db.jdbc.update("UPDATE fc_download_task SET status='CANCELLED',updated_at=CURRENT_TIMESTAMP " +
                    "WHERE id=? AND status IN ('PENDING','RUNNING')", taskId) > 0) {
                db.log(actor, "CANCEL_PACKAGE", taskId, null);
            }
            return null;
        });
    }

    static Map<String, Object> requireAvailable(FileStore db, String id) {
        Map<String, Object> task = db.row(TASK, id, false);
        if (!"COMPLETED".equals(task.get("status")) || db.find("SELECT id FROM fc_download_task WHERE id=? AND expires_at>CURRENT_TIMESTAMP", id) == null) {
            throw new ApiException(410, "下载包尚未就绪或已经过期");
        }
        return task;
    }

    private Map<String, Object> authorized(String taskId) {
        String actor = access.user();
        Map<String, Object> task = requireAvailable(db, taskId);
        access.checkTask(task, actor, Action.PACKAGE);
        String scene = text(task, "scene");
        String business = text(task, "business_id");
        List<Attachment> current = access.policy.attachments(scene, business);
        Map<String, Attachment> references = new LinkedHashMap<>();
        for (Attachment entry : current) {
            references.put(entry.reference, entry);
        }
        for (Map<String, Object> item : items(taskId)) {
            Attachment entry = references.get(item.get("reference"));
            if (entry == null) {
                throw new ApiException(409, "附件清单已变化，请重新打包");
            }
            access.check(actor, Action.DOWNLOAD, scene, business, entry.problemId);
        }
        return task;
    }

    Map<String, Object> ticket(String taskId) {
        Map<String, Object> task = authorized(taskId);
        return content.issue(access.user(), "", descriptor(task), Action.DOWNLOAD, taskId);
    }

    private StoredFile descriptor(Map<String, Object> task) {
        return new StoredFile(text(task, "provider"), text(task, "storage_key"), "附件包.zip");
    }

    void download(String taskId, boolean byTicket, HttpServletRequest request, HttpServletResponse response) throws IOException {
        Map<String, Object> task = byTicket ? requireAvailable(db, taskId) : authorized(taskId);
        if (!byTicket) {
            db.log(access.user(), "DOWNLOAD", taskId, "附件包.zip");
        }
        if (!text(task, "storage_key").isEmpty()) {
            content.send(descriptor(task), Action.DOWNLOAD, request, response);
            return;
        }
        response.setContentType("application/zip");
        response.setHeader("Content-Disposition", "attachment; filename=attachments.zip");
        response.setHeader("Cache-Control", "private, no-store");
        if (!"HEAD".equals(request.getMethod())) {
            writeZip(taskId, response.getOutputStream(), null);
        }
    }

    private List<Map<String, Object>> items(String taskId) {
        return db.jdbc.queryForList("SELECT * FROM fc_download_item WHERE task_id=? ORDER BY item_number", taskId);
    }

    private void writeZip(String taskId, OutputStream output, String lease) throws IOException {
        List<Map<String, Object>> files = items(taskId);
        if (files.isEmpty()) {
            throw new ApiException(410, "附件包已过期");
        }
        // Do not close the HTTP stream or finish a valid-looking partial archive after a failed read.
        try (Archive zip = new Archive(output)) {
            for (Map<String, Object> item : files) {
                StorageProvider provider = access.storage.get(text(item, "provider"));
                String key = text(item, "storage_key");
                long length = provider.size(key);
                if (length <= 0 || number(item, "size_bytes") >= 0 && length != number(item, "size_bytes")) {
                    throw new ApiException(422, "附件长度异常，打包已中止");
                }
                zip.putNextEntry(new ZipEntry(item.get("item_number") + "_" + item.get("file_name")));
                provider.readTo(key, 0, length, zip);
                zip.closeEntry();
                if (lease != null && db.jdbc.update("UPDATE fc_download_task SET processed=?,updated_at=CURRENT_TIMESTAMP " +
                        "WHERE id=? AND lease_token=? AND status='RUNNING'", item.get("item_number"), taskId, lease) != 1) {
                    throw new ApiException(409, "任务已取消");
                }
            }
            zip.finish();
        }
    }

    private static final class Archive extends ZipOutputStream {
        Archive(OutputStream out) {
            super(out);
            setLevel(Deflater.NO_COMPRESSION);
        }

        @Override public void close() {
            def.end();
        }
    }

    void build(String taskId, String lease) throws IOException {
        Map<String, Object> task = db.row(TASK, taskId, false);
        StorageProvider storage = access.storage.get(text(task, "provider"));
        Path temp = Files.createTempFile("file-center-", ".zip");
        try {
            try (OutputStream output = new BufferedOutputStream(Files.newOutputStream(temp))) {
                writeZip(taskId, output, lease);
            }
            if (!Jobs.renew(db, TASK, taskId, lease, "RUNNING")) {
                return;
            }
            long size = Files.size(temp);
            String key;
            try (InputStream stream = Files.newInputStream(temp)) {
                key = storage.put(stream, size, "zip");
            }
            db.tx(() -> {
                UploadService.discardOnRollback(storage, key);
                int changed = db.jdbc.update("UPDATE fc_download_task SET storage_key=?,size_bytes=?,status='COMPLETED'," +
                                "lease_until=NULL,lease_token=NULL,updated_at=CURRENT_TIMESTAMP,expires_at=? " +
                                "WHERE id=? AND lease_token=? AND status='RUNNING'", key, size,
                        Timestamp.from(Instant.now().plus(access.settings.packageTtl)), taskId, lease);
                if (changed != 1) {
                    throw new ApiException(409, "任务已取消");
                }
                return null;
            });
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
