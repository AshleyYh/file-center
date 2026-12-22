package com.filecenter.spring;

import com.filecenter.core.ApiException;
import com.filecenter.core.Attachment;
import com.filecenter.core.FilePermissionProvider.Action;
import com.filecenter.core.StorageProvider;
import com.filecenter.core.StoredFile;
import com.filecenter.persistence.FileStore;
import org.springframework.dao.TransientDataAccessException;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.NoSuchFileException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipOutputStream;

import static com.filecenter.core.FileSupport.*;
import static com.filecenter.persistence.FileStore.*;

final class PackageService {
    static final String TASK = "fc_download_task";
    private static final String EXPIRED = "(status='EXPIRED' OR (status IN ('PENDING','RUNNING','COMPLETED') " +
            "AND expires_at<=CURRENT_TIMESTAMP))";
    private static final String TASK_QUERY = "SELECT t.*, f.file_name AS single_name, f.problem_id, " +
            "CASE WHEN " + EXPIRED + " THEN 1 ELSE 0 END AS expired " +
            "FROM fc_download_task t LEFT JOIN fc_download_item f ON t.package_mode='FILE' " +
            "AND f.task_id=t.id AND f.item_number=1 WHERE t.project_id=?";
    private static final String ASYNC_NOTICE = "已转入后台打包，可在“我的下载任务”查看进度和下载";
    private static final String FILE_NOTICE = "已转入后台准备，可在“我的下载任务”查看进度和下载";
    private static final long LOOKUP_BUDGET = TimeUnit.SECONDS.toNanos(3);
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    final int maxAttempts;
    private final FileAccess access;
    private final FileStore db;
    private final ContentService content;
    // A stalled FastDFS size call must not hold up the request or create an unbounded queue.
    private final ThreadPoolExecutor lookups = new ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), work -> {
                Thread thread = new Thread(work, "file-center-size");
                thread.setDaemon(true);
                return thread;
            });

    PackageService(FileAccess access, ContentService content) {
        this.access = access;
        this.db = access.db;
        this.content = content;
        this.maxAttempts = access.settings.packageMaxAttempts;
    }

    Map<String, Object> create(String scene, String business) {
        return create(scene, business, "AUTO");
    }

    void close() {
        lookups.shutdownNow();
    }

    Map<String, Object> downloadFile(String scene, String business, String problem, String reference) {
        if (problem.length() > 96 || problem.indexOf(0) >= 0) {
            throw new ApiException(400, "附件业务标识无效");
        }
        String actor = access.user();
        StoredFile file = access.resolve(actor, scene, business, problem, reference, Action.DOWNLOAD);
        long size = file.size;
        if (access.settings.asyncZip && size < 0) {
            size = legacySize(file, System.nanoTime() + LOOKUP_BUDGET);
        }
        if (!needsBackground(size)) {
            String fileId = reference.startsWith("fc:") ? fileId(reference) : "";
            return content.issue(actor, fileId, file, Action.DOWNLOAD, "");
        }
        String taskId = id();
        String name = safeName(file.name);
        Object[] item = {taskId, 1, problem, reference, name, file.provider, file.key, size};
        return save(taskId, actor, scene, business, file.provider, "FILE", name,
                size < 0 ? null : size, Collections.singletonList(item));
    }

    Map<String, Object> retryFile(String taskId) {
        Map<String, Object> task = task(taskId);
        access.checkTask(task, access.user(), Action.DOWNLOAD);
        if (!single(task)) {
            throw new ApiException(400, "请从原业务重新创建附件包");
        }
        if (number(task, "expired") == 0 && ("PENDING".equals(task.get("status")) || "RUNNING".equals(task.get("status")))) {
            return view(task);
        }
        return downloadFile(text(task, "scene"), text(task, "business_id"), text(task, "problem_id"),
                text(singleItem(taskId), "reference"));
    }

    private boolean needsBackground(long size) {
        return access.settings.asyncZip && (size < 0 || size >= access.settings.zipThreshold);
    }

    Map<String, Object> create(String scene, String business, String mode) {
        String actor = access.user();
        access.check(actor, Action.PACKAGE, scene, business, "");
        boolean background = "ASYNC".equals(mode);
        if (mode != null && !"AUTO".equals(mode) && !background) {
            throw new ApiException(400, "打包模式仅支持 AUTO 或 ASYNC");
        }
        if (background && !access.settings.asyncZip) {
            throw new ApiException(400, "后台打包未开启");
        }
        if (access.policy == null) {
            throw new ApiException(400, "该业务未配置打包清单");
        }
        List<Attachment> attachments = access.policy.attachments(scene, business);
        if (attachments.isEmpty()) {
            throw new ApiException(404, "没有可下载的附件");
        }
        String taskId = id();
        String name = packageName(access.policy.packageName(scene, business));
        List<Object[]> items = new ArrayList<>();
        Map<String, Long> sizes = new HashMap<>();
        long deadline = System.nanoTime() + LOOKUP_BUDGET;
        long totalBytes = 0;
        boolean unknownSize = false;
        for (Attachment attachment : attachments) {
            String reference = attachment.reference;
            if (reference == null || reference.isEmpty()) {
                throw new ApiException(422, "附件缺少文件地址，请核对案件材料");
            }
            StoredFile file = access.resolve(actor, scene, business, attachment.problemId, reference, Action.DOWNLOAD);
            long size = file.size;
            if (size < 0 && !background && !unknownSize && !needsBackground(totalBytes)) {
                size = sizes.computeIfAbsent(file.provider + ":" + file.key, key -> legacySize(file, deadline));
            }
            if (size < 0) {
                unknownSize = true;
            } else {
                totalBytes = Math.addExact(totalBytes, size);
            }
            items.add(new Object[]{taskId, items.size() + 1, attachment.problemId == null ? "" : attachment.problemId,
                    reference, safeName(attachment.name), file.provider, file.key, size});
        }
        boolean async = background || needsBackground(unknownSize ? -1 : totalBytes);
        String provider = access.storage.get(access.settings.providerFor(scene)).id();
        Map<String, Object> result = save(taskId, actor, scene, business, provider, async ? "ASYNC" : "STREAM", name,
                unknownSize ? null : totalBytes, items);
        // The known subtotal can already exceed the threshold before we probe all legacy files.
        if (unknownSize && needsBackground(totalBytes)) {
            result.put("notice", "文件较大，" + ASYNC_NOTICE);
        }
        return result;
    }

    private Map<String, Object> save(String taskId, String actor, String scene, String business,
                                     String provider, String mode, String name, Long sourceBytes, List<Object[]> items) {
        boolean async = !"STREAM".equals(mode);
        boolean single = "FILE".equals(mode);
        return db.tx(() -> {
            db.jdbc.update("INSERT INTO fc_download_task(id,project_id,owner_id,scene,business_id,status,total,processed," +
                            "package_name,package_mode,source_bytes,provider,created_at,updated_at,expires_at) " +
                            "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,?)",
                    taskId, db.project, actor, scene, business, async ? "PENDING" : "COMPLETED", items.size(),
                    async ? 0 : items.size(), single ? null : name, mode, sourceBytes, provider,
                    Timestamp.from(Instant.now().plus(access.settings.packageTtl)));
            db.jdbc.batchUpdate("INSERT INTO fc_download_item(task_id,item_number,problem_id,reference,file_name,provider,storage_key,size_bytes) " +
                    "VALUES(?,?,?,?,?,?,?,?)", items);
            db.log(actor, single ? "PREPARE_DOWNLOAD" : "PACKAGE", taskId, name);
            return view(task(taskId));
        });
    }

    private long legacySize(StoredFile file, long deadline) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            return -1;
        }
        Future<Long> lookup;
        try {
            lookup = lookups.submit(() -> access.storage.get(file.provider).size(file.key));
        } catch (RejectedExecutionException busy) {
            return -1;
        }
        try {
            long size = lookup.get(remaining, TimeUnit.NANOSECONDS);
            if (size == 0) {
                throw new ApiException(422, "附件内容为空");
            }
            return size;
        } catch (TimeoutException timeout) {
            lookup.cancel(true);
            return -1;
        } catch (InterruptedException interrupted) {
            lookup.cancel(true);
            Thread.currentThread().interrupt();
            throw new ApiException(503, "下载请求已中断");
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (isTransient(cause)) {
                return -1;
            }
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            throw new IllegalStateException(cause);
        }
    }

    static boolean isTransient(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ApiException) {
                int status = ((ApiException) cause).getStatus();
                return status == 408 || status == 429 || status == 502 || status == 503 || status == 504;
            }
            if (cause instanceof FileNotFoundException || cause instanceof NoSuchFileException || cause instanceof ZipException) {
                return false;
            }
            if (cause instanceof IOException || cause instanceof TransientDataAccessException) {
                return true;
            }
        }
        return false;
    }

    private static String packageName(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return "附件包.zip";
        }
        String stem = safeName(raw.trim()).replaceFirst("(?i)[.]zip$", "");
        if (stem.length() > 246) {
            int end = Character.isHighSurrogate(stem.charAt(245)) ? 245 : 246;
            stem = stem.substring(0, end);
        }
        return stem.isEmpty() ? "附件包.zip" : stem + ".zip";
    }

    private Map<String, Object> task(String id) {
        Map<String, Object> row = db.find(TASK_QUERY + " AND id=?", db.project, id);
        if (row == null) {
            throw new ApiException(404, "下载任务不存在");
        }
        return row;
    }

    private static String date(Object value) {
        LocalDateTime time = value instanceof Timestamp ? ((Timestamp) value).toLocalDateTime() : (LocalDateTime) value;
        return time.format(DATE_TIME);
    }

    private static boolean single(Map<String, Object> task) {
        return "FILE".equals(task.get("package_mode"));
    }

    private static Action taskAction(Map<String, Object> task) {
        return single(task) ? Action.DOWNLOAD : Action.PACKAGE;
    }

    private static String taskName(Map<String, Object> task) {
        return single(task) ? safeName(text(task, "single_name")) : packageName(text(task, "package_name"));
    }

    private String notice(Map<String, Object> task) {
        Object size = task.get("source_bytes");
        String reason = size != null && ((Number) size).longValue() >= access.settings.zipThreshold ? "文件较大，" : "";
        return reason + (single(task) ? FILE_NOTICE : ASYNC_NOTICE);
    }

    private Map<String, Object> view(Map<String, Object> task) {
        boolean expired = number(task, "expired") == 1;
        String state = expired ? "EXPIRED" : text(task, "status");
        String mode = text(task, "package_mode");
        if (mode.isEmpty()) {
            boolean stream = "COMPLETED".equals(task.get("status")) && task.get("storage_key") == null && number(task, "size_bytes") == 0;
            mode = stream ? "STREAM" : "ASYNC";
        }
        int total = (int) number(task, "total");
        int processed = (int) number(task, "processed");
        int progress = total == 0 ? 0 : (int) (100L * processed / total);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("taskId", task.get("id"));
        result.put("scene", task.get("scene"));
        result.put("businessId", task.get("business_id"));
        result.put("fileName", taskName(task));
        result.put("kind", single(task) ? "FILE" : "PACKAGE");
        result.put("mode", single(task) ? "ASYNC" : mode);
        result.put("status", state);
        result.put("processed", processed);
        result.put("total", total);
        result.put("percent", "COMPLETED".equals(task.get("status")) ? 100 : Math.min(99, progress));
        result.put("sourceBytes", task.get("source_bytes"));
        result.put("sizeBytes", task.get("size_bytes"));
        result.put("attemptCount", task.get("attempt_count"));
        result.put("maxAttempts", maxAttempts);
        result.put("error", task.get("error"));
        result.put("notice", "PENDING".equals(state) || "RUNNING".equals(state) ? notice(task) : "");
        result.put("createdAt", date(task.get("created_at")));
        result.put("updatedAt", date(task.get("updated_at")));
        result.put("expiresAt", date(task.get("expires_at")));
        result.put("expired", expired);
        return result;
    }

    Map<String, Object> list(int page, int size, String status) {
        String actor = access.user();
        if (page < 1 || size < 1) {
            throw new ApiException(400, "分页参数无效");
        }
        size = Math.min(size, 100);
        String filter = " AND owner_id=?";
        List<Object> args = new ArrayList<>(Arrays.asList(db.project, actor));
        if ("EXPIRED".equals(status)) {
            filter += " AND " + EXPIRED;
        } else if (status != null && !status.isEmpty() && !"ALL".equals(status)) {
            if (!Arrays.asList("PENDING", "RUNNING", "COMPLETED", "FAILED", "CANCELLED").contains(status)) {
                throw new ApiException(400, "下载任务状态无效");
            }
            filter += " AND NOT " + EXPIRED + " AND status=?";
            args.add(status);
        }
        List<Map<String, Object>> rows = db.jdbc.queryForList(TASK_QUERY + filter +
                " ORDER BY created_at DESC,id DESC", args.toArray());
        Map<String, Boolean> decisions = new HashMap<>();
        List<Map<String, Object>> visible = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            if (canView(actor, row, decisions)) {
                visible.add(row);
            }
        }
        int total = visible.size();
        int from = (int) Math.min(total, (long) (page - 1) * size);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : visible.subList(from, Math.min(total, from + size))) {
            items.add(view(row));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total", (long) total);
        result.put("page", page);
        result.put("size", size);
        result.put("items", items);
        return result;
    }

    private boolean canView(String actor, Map<String, Object> row, Map<String, Boolean> decisions) {
        String scene = text(row, "scene");
        String business = text(row, "business_id");
        String problem = text(row, "problem_id");
        Action action = taskAction(row);
        String key = action.name() + '\u0000' + scene + '\u0000' + business + '\u0000' + problem;
        return decisions.computeIfAbsent(key,
                ignored -> access.allows(actor, action, scene, business, problem));
    }

    Map<String, Object> status(String taskId) {
        String actor = access.user();
        Map<String, Object> task = task(taskId);
        access.checkTask(task, actor, taskAction(task));
        return view(task);
    }

    void cancel(String taskId, boolean admin) {
        String actor = admin ? access.admin(false) : access.user();
        Map<String, Object> task = task(taskId);
        if (!admin) {
            access.checkTask(task, actor, taskAction(task));
        }
        db.tx(() -> {
            if (db.jdbc.update("UPDATE fc_download_task SET status='CANCELLED',updated_at=CURRENT_TIMESTAMP," +
                    "lease_token=NULL,lease_until=NULL,error=NULL WHERE project_id=? AND id=? " +
                    "AND status IN ('PENDING','RUNNING') AND expires_at>CURRENT_TIMESTAMP", db.project, taskId) > 0) {
                db.log(actor, single(task) ? "CANCEL_DOWNLOAD" : "CANCEL_PACKAGE", taskId, taskName(task));
            }
            return null;
        });
    }

    private Map<String, Object> requireAvailable(String id, boolean byTicket) {
        Map<String, Object> task = task(id);
        if (!byTicket) {
            access.checkTask(task, access.user(), taskAction(task));
        }
        if (!"COMPLETED".equals(task.get("status")) || number(task, "expired") != 0
                || "ASYNC".equals(task.get("package_mode")) && text(task, "storage_key").isEmpty()) {
            throw new ApiException(410, "下载任务尚未就绪或已经过期");
        }
        if (!byTicket && !single(task)) {
            checkManifest(task);
        }
        return task;
    }

    private void checkManifest(Map<String, Object> task) {
        String actor = access.user();
        String scene = text(task, "scene");
        String business = text(task, "business_id");
        List<Map<String, Object>> saved = items(text(task, "id"));
        if (saved.isEmpty() || saved.size() != number(task, "total")) {
            throw new ApiException(409, "附件清单不完整，请重新打包");
        }
        // Older manifests lack problem IDs. Verify the count and permissions of every matching entry.
        boolean legacy = saved.get(0).get("problem_id") == null;
        Map<List<String>, Integer> remaining = new HashMap<>();
        for (Map<String, Object> item : saved) {
            List<String> key = Arrays.asList(text(item, "reference"), text(item, "file_name"), text(item, "problem_id"));
            remaining.merge(key, 1, Integer::sum);
        }
        for (Attachment entry : access.policy.attachments(scene, business)) {
            String problem = legacy || entry.problemId == null ? "" : entry.problemId;
            List<String> key = Arrays.asList(entry.reference, safeName(entry.name), problem);
            Integer count = remaining.get(key);
            if (count != null) {
                access.check(actor, Action.DOWNLOAD, scene, business, entry.problemId);
                remaining.put(key, count - 1);
            }
        }
        if (remaining.values().stream().anyMatch(count -> count != 0)) {
            throw new ApiException(409, "附件清单已变化，请重新打包");
        }
    }

    Map<String, Object> ticket(String taskId) {
        Map<String, Object> task = requireAvailable(taskId, false);
        return content.issue(access.user(), "", descriptor(task, false), Action.DOWNLOAD, taskId);
    }

    private StoredFile descriptor(Map<String, Object> task, boolean byTicket) {
        if (!single(task)) {
            return new StoredFile(text(task, "provider"), text(task, "storage_key"), taskName(task));
        }
        Map<String, Object> item = singleItem(text(task, "id"));
        String reference = text(item, "reference");
        String scene = text(task, "scene");
        String business = text(task, "business_id");
        String problem = text(task, "problem_id");
        if (!byTicket) {
            StoredFile current = access.resolve(access.user(), scene, business, problem, reference, Action.DOWNLOAD);
            if (!current.provider.equals(item.get("provider")) || !current.key.equals(item.get("storage_key"))) {
                throw new ApiException(409, "原附件已更新，请重新下载");
            }
        } else if (reference.startsWith("fc:")) {
            access.checkContext(db.row("fc_file", fileId(reference), false), scene, business, problem);
        }
        return new StoredFile(text(item, "provider"), text(item, "storage_key"), taskName(task), number(task, "size_bytes"));
    }

    void download(String taskId, boolean byTicket, HttpServletRequest request, HttpServletResponse response) throws IOException {
        Map<String, Object> task = requireAvailable(taskId, byTicket);
        StoredFile file = descriptor(task, byTicket);
        if (!byTicket) {
            db.log(access.user(), "DOWNLOAD", taskId, file.name);
        }
        if (!file.key.isEmpty()) {
            content.send(file, Action.DOWNLOAD, request, response);
            return;
        }
        response.setContentType("application/zip");
        ContentService.setDisposition(response, file.name, false);
        response.setHeader("Cache-Control", "private, no-store");
        if (!"HEAD".equals(request.getMethod())) {
            writeZip(taskId, response.getOutputStream(), null);
        }
    }

    private List<Map<String, Object>> items(String taskId) {
        return db.jdbc.queryForList("SELECT * FROM fc_download_item WHERE task_id=? ORDER BY item_number", taskId);
    }

    private Map<String, Object> singleItem(String taskId) {
        Map<String, Object> item = db.find("SELECT * FROM fc_download_item WHERE task_id=? AND item_number=1", taskId);
        if (item == null) {
            throw new ApiException(410, "下载任务的原附件已失效");
        }
        return item;
    }

    private long checkedSize(Map<String, Object> item) {
        long length = access.storage.get(text(item, "provider")).size(text(item, "storage_key"));
        if (length < 0) {
            throw new ApiException(503, "暂时无法获取附件长度");
        }
        long expected = number(item, "size_bytes");
        if (length == 0 || expected >= 0 && length != expected) {
            throw new ApiException(422, "附件长度异常，下载任务已中止");
        }
        return length;
    }

    private long writeZip(String taskId, OutputStream output, String lease) throws IOException {
        List<Map<String, Object>> files = items(taskId);
        if (files.isEmpty()) {
            throw new ApiException(410, "附件包已过期");
        }
        long sourceBytes = 0;
        // Do not close the HTTP stream or finish a valid-looking partial archive after a failed read.
        try (Archive zip = new Archive(output)) {
            for (Map<String, Object> item : files) {
                StorageProvider provider = access.storage.get(text(item, "provider"));
                String key = text(item, "storage_key");
                long length = checkedSize(item);
                zip.putNextEntry(new ZipEntry(item.get("item_number") + "_" + item.get("file_name")));
                provider.readTo(key, 0, length, zip);
                zip.closeEntry();
                sourceBytes = Math.addExact(sourceBytes, length);
                if (lease != null && db.jdbc.update("UPDATE fc_download_task SET processed=?,updated_at=CURRENT_TIMESTAMP " +
                        "WHERE project_id=? AND id=? AND lease_token=? AND status='RUNNING' " +
                        "AND expires_at>CURRENT_TIMESTAMP AND lease_until>CURRENT_TIMESTAMP",
                        item.get("item_number"), db.project, taskId, lease) != 1) {
                    throw new ApiException(409, "任务已取消");
                }
            }
            zip.finish();
        }
        return sourceBytes;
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
        Map<String, Object> task = task(taskId);
        if (!lease.equals(task.get("lease_token")) || !"RUNNING".equals(task.get("status")) || number(task, "expired") != 0) {
            return;
        }
        if (single(task)) {
            // Only a generated ZIP belongs to the task. Cleanup must never delete the original file.
            long size = checkedSize(singleItem(taskId));
            finish(taskId, lease, null, size, size);
            return;
        }
        StorageProvider storage = access.storage.get(text(task, "provider"));
        AppendZipOutput output = new AppendZipOutput(storage, "zip", access.settings.packageChunkSize, () -> {
            if (!Jobs.renew(db, TASK, taskId, lease, "RUNNING")) {
                throw new ApiException(409, "任务已取消");
            }
        });
        boolean published = false;
        try {
            long sourceBytes = writeZip(taskId, output, lease);
            output.finish();
            String key = output.key();
            long size = output.size();
            if (key == null || size <= 0 || storage.size(key) != size) {
                throw new ApiException(503, "附件包写入长度异常，请稍后重试");
            }
            if (!Jobs.renew(db, TASK, taskId, lease, "RUNNING")) {
                return;
            }
            db.tx(() -> {
                UploadService.discardOnRollback(db, storage, key);
                finish(taskId, lease, key, size, sourceBytes);
                return null;
            });
            published = true;
        } finally {
            if (!published) {
                output.abort();
            }
        }
    }

    private static final class AppendZipOutput extends OutputStream {
        private final StorageProvider storage;
        private final String extension;
        private final Runnable beforeChunk;
        private final byte[] buffer;
        private int buffered;
        private long written;
        private String key;
        private boolean finished;

        private AppendZipOutput(StorageProvider storage, String extension, int chunkSize, Runnable beforeChunk) {
            this.storage = storage;
            this.extension = extension;
            this.beforeChunk = beforeChunk;
            buffer = new byte[chunkSize];
        }

        @Override
        public void write(int value) throws IOException {
            ensureOpen();
            if (buffered == buffer.length) {
                flushChunk();
            }
            buffer[buffered++] = (byte) value;
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            ensureOpen();
            if (bytes == null) {
                throw new NullPointerException();
            }
            if (offset < 0 || length < 0 || offset > bytes.length - length) {
                throw new IndexOutOfBoundsException();
            }
            while (length > 0) {
                if (buffered == buffer.length) {
                    flushChunk();
                }
                int count = Math.min(length, buffer.length - buffered);
                System.arraycopy(bytes, offset, buffer, buffered, count);
                buffered += count;
                offset += count;
                length -= count;
            }
        }

        @Override
        public void flush() throws IOException {
            ensureOpen();
            flushChunk();
        }

        @Override
        public void close() throws IOException {
            finish();
        }

        private void ensureOpen() {
            if (finished) {
                throw new IllegalStateException("附件包输出流已关闭");
            }
        }

        private void flushChunk() {
            if (buffered == 0) {
                return;
            }
            beforeChunk.run();
            InputStream chunk = new ByteArrayInputStream(buffer, 0, buffered);
            if (key == null) {
                key = storage.begin(chunk, buffered, extension);
            } else {
                storage.write(key, written, chunk, buffered);
            }
            written += buffered;
            buffered = 0;
        }

        private void finish() throws IOException {
            if (finished) {
                return;
            }
            flushChunk();
            finished = true;
        }

        private String key() {
            return key;
        }

        private long size() {
            return written;
        }

        private void abort() {
            if (key == null) {
                return;
            }
            try {
                storage.delete(key);
            } catch (RuntimeException ignored) {
                // Unreferenced storage objects are also reclaimed by the lifecycle cleanup.
            }
        }
    }

    private void finish(String taskId, String lease, String key, long size, long sourceBytes) {
        int changed = db.jdbc.update("UPDATE fc_download_task SET storage_key=?,size_bytes=?,source_bytes=?," +
                        "processed=total,status='COMPLETED',error=NULL,lease_until=NULL,lease_token=NULL," +
                        "updated_at=CURRENT_TIMESTAMP,expires_at=? " +
                        "WHERE project_id=? AND id=? AND lease_token=? AND status='RUNNING' " +
                        "AND expires_at>CURRENT_TIMESTAMP AND lease_until>CURRENT_TIMESTAMP",
                key, size, sourceBytes, Timestamp.from(Instant.now().plus(access.settings.packageTtl)), db.project, taskId, lease);
        if (changed != 1) {
            throw new ApiException(409, "下载任务已取消或已过期");
        }
    }
}
