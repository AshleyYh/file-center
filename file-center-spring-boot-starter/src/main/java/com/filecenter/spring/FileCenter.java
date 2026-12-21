package com.filecenter.spring;

import com.filecenter.core.FilePermissionProvider.Action;
import com.filecenter.core.StorageProvider;
import com.filecenter.core.StoredFile;
import com.filecenter.persistence.TicketStore;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/** Host entry points. Attachments are synchronized in the transaction that persists the form. */
public final class FileCenter implements AutoCloseable {
    final FileAccess access;
    final UploadService uploads;
    final ContentService content;
    final PackageService packages;
    final Lifecycle lifecycle;

    FileCenter(FileAccess access, TicketStore tickets) {
        this.access = access;
        uploads = new UploadService(access);
        content = new ContentService(access, tickets);
        packages = new PackageService(access, content);
        lifecycle = new Lifecycle(access);
    }

    public String project() {
        return access.db.project;
    }

    @Override public void close() {
        packages.close();
    }

    public void syncAttachments(String scene, String businessId, String problemId,
                                Collection<String> before, Collection<String> after) {
        lifecycle.sync(scene, businessId, problemId, before, after);
    }

    public void requireDownload(String scene, String businessId, String problemId, String reference) {
        access.resolve(access.user(), scene, businessId, problemId, reference, Action.DOWNLOAD);
    }

    public void downloadTo(String scene, String businessId, String problemId, String reference, OutputStream out) throws IOException {
        String user = access.user();
        StoredFile file = access.resolve(user, scene, businessId, problemId, reference, Action.DOWNLOAD);
        StorageProvider storage = access.storage.get(file.provider);
        access.db.log(user, "DOWNLOAD", businessId, file.name);
        storage.readTo(file.key, 0, storage.size(file.key), out);
    }

    Map<String, Object> clientConfig() {
        FileCenterSettings settings = access.settings;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("chunkSize", settings.chunkSize);
        result.put("maxFileSize", settings.chunked ? settings.maxSize : Math.min(settings.maxSize, settings.threshold));
        result.put("maxConcurrentFiles", settings.concurrency);
        result.put("batchUploadParts", settings.partsPerRequest);
        result.put("parallelUploadParts", settings.parallelParts);
        result.put("maxRetries", settings.retries);
        result.put("instantUploadEnabled", settings.instant != FileCenterSettings.Scope.OFF);
        result.put("chunkThreshold", settings.threshold);
        result.put("extensions", settings.extensions);
        result.put("resumeEnabled", settings.resume);
        result.put("asyncZipEnabled", settings.asyncZip);
        result.put("asyncZipThreshold", settings.zipThreshold);
        result.put("packageMaxAttempts", settings.packageMaxAttempts);
        return result;
    }

    public void requireAdmin() {
        access.admin(false);
    }

    public Map<String, Object> config() {
        requireAdmin();
        Map<String, Object> result = clientConfig();
        FileCenterSettings settings = access.settings;
        result.put("authEnabled", settings.auth);
        result.put("permissionEnabled", settings.permissions);
        result.put("ticketEnabled", settings.tickets);
        result.put("storageProvider", settings.defaultProvider);
        result.put("unboundHours", settings.unboundTtl.toHours());
        result.put("trashDays", settings.trashTtl.toDays());
        result.put("instantScope", settings.instant.name());
        result.put("deduplicationScope", settings.dedup.name());
        return result;
    }

    public Map<String, Object> storageStatus() {
        requireAdmin();
        StorageProvider provider = access.storage.get(access.settings.defaultProvider);
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("provider", provider.id());
        status.put("type", provider.type());
        try {
            status.putAll(provider.status());
        } catch (RuntimeException unavailable) {
            status.put("available", false);
        }
        return status;
    }

    public Map<String, Object> adminTicket(String fileId, String purpose) {
        return content.adminTicket(fileId, purpose);
    }

    public void cancelUploadAsAdmin(String uploadId) {
        uploads.cancel(uploadId, true);
    }

    public void cancelPackageAsAdmin(String taskId) {
        packages.cancel(taskId, true);
    }

    public void trash(String fileId) {
        lifecycle.manage(fileId, false);
    }

    public void restore(String fileId) {
        lifecycle.manage(fileId, true);
    }

    public void cleanup() {
        String actor = access.admin(false);
        lifecycle.cleanup();
        access.db.log(actor, "CLEANUP", project(), null);
    }
}
