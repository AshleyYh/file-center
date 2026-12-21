package com.filecenter.spring;

import com.filecenter.core.ApiException;
import com.filecenter.persistence.FileStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static com.filecenter.core.FileSupport.id;

/** Each node has bounded workers. SQL leases and compare-and-set completion fence a stale worker. */
final class Jobs implements InitializingBean, DisposableBean {
    private static final Logger log = LoggerFactory.getLogger(Jobs.class);
    private static final String AVAILABLE = "(lease_until IS NULL OR lease_until<=CURRENT_TIMESTAMP)";
    private static final String UPLOAD_READY = "project_id=? AND status='VERIFYING' AND " + AVAILABLE;
    private static final String PACKAGE_ACTIVE = "project_id=? AND status IN ('PENDING','RUNNING')";
    private static final String PACKAGE_READY = PACKAGE_ACTIVE + " AND expires_at>CURRENT_TIMESTAMP " +
            "AND attempt_count<? AND " + AVAILABLE;
    private static final String PACKAGE_FAILED = "下载任务失败，请核对文件后重试";
    private final FileStore db;
    private final UploadService uploads;
    private final PackageService packages;
    private final Lifecycle lifecycle;
    private final ScheduledExecutorService workers = Executors.newScheduledThreadPool(3,
            new CustomizableThreadFactory("file-center-"));
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(
            new CustomizableThreadFactory("file-center-lease-"));

    Jobs(FileStore db, UploadService uploads, PackageService packages, Lifecycle lifecycle) {
        this.db = db;
        this.uploads = uploads;
        this.packages = packages;
        this.lifecycle = lifecycle;
    }

    @Override
    public void afterPropertiesSet() {
        workers.scheduleWithFixedDelay(() -> run(true), 1, 1, TimeUnit.SECONDS);
        workers.scheduleWithFixedDelay(() -> run(false), 1, 2, TimeUnit.SECONDS);
        if (lifecycle.enabled()) {
            workers.scheduleWithFixedDelay(() -> {
                try {
                    lifecycle.cleanup();
                } catch (RuntimeException e) {
                    log.error("File cleanup failed", e);
                }
            }, 1, 10, TimeUnit.MINUTES);
        }
    }

    private static Timestamp until() {
        return Timestamp.from(Instant.now().plusSeconds(120));
    }

    static boolean renew(FileStore db, String table, String task, String lease, String state) {
        String expiry = PackageService.TASK.equals(table) ? " AND expires_at>CURRENT_TIMESTAMP AND lease_until>CURRENT_TIMESTAMP" : "";
        return db.jdbc.update("UPDATE " + table + " SET lease_until=? WHERE project_id=? AND id=? AND lease_token=? AND status=?" + expiry,
                until(), db.project, task, lease, state) == 1;
    }

    void run(boolean upload) {
        try {
            if (!upload) {
                runPackages();
                return;
            }
            List<String> tasks = db.jdbc.queryForList("SELECT id FROM fc_upload_task WHERE " + UPLOAD_READY +
                    " ORDER BY created_at LIMIT 5", String.class, db.project);
            for (String task : tasks) {
                String lease = id();
                int changed = db.jdbc.update("UPDATE fc_upload_task SET lease_token=?,lease_until=? " +
                        "WHERE id=? AND " + UPLOAD_READY, lease, until(), task, db.project);
                if (changed != 0) {
                    execute(true, "fc_upload_task", "VERIFYING", task, lease);
                }
            }
        } catch (RuntimeException e) {
            log.error("File Center task dispatch failed", e);
        }
    }

    private void runPackages() {
        db.jdbc.update("UPDATE fc_download_task SET status='EXPIRED',error=NULL,lease_token=NULL,lease_until=NULL," +
                "updated_at=CURRENT_TIMESTAMP WHERE " + PACKAGE_ACTIVE + " AND expires_at<=CURRENT_TIMESTAMP", db.project);
        // A worker that disappears on its last attempt cannot report its own failure.
        db.jdbc.update("UPDATE fc_download_task SET status='FAILED',error=?,lease_token=NULL,lease_until=NULL," +
                        "updated_at=CURRENT_TIMESTAMP WHERE " + PACKAGE_ACTIVE +
                        " AND expires_at>CURRENT_TIMESTAMP AND attempt_count>=? AND " + AVAILABLE,
                PACKAGE_FAILED, db.project, packages.maxAttempts);
        List<String> tasks = db.jdbc.queryForList("SELECT id FROM fc_download_task WHERE " + PACKAGE_READY +
                " ORDER BY created_at,id LIMIT 5", String.class, db.project, packages.maxAttempts);
        for (String task : tasks) {
            String lease = id();
            int changed = db.jdbc.update("UPDATE fc_download_task SET status='RUNNING',lease_token=?,lease_until=?," +
                            "attempt_count=attempt_count+1,processed=0,error=NULL,updated_at=CURRENT_TIMESTAMP " +
                            "WHERE id=? AND " + PACKAGE_READY,
                    lease, until(), task, db.project, packages.maxAttempts);
            if (changed == 1) {
                execute(false, PackageService.TASK, "RUNNING", task, lease);
            }
        }
    }

    private void execute(boolean upload, String table, String state, String task, String lease) {
        ScheduledFuture<?> pulse = heartbeat.scheduleWithFixedDelay(() -> renew(db, table, task, lease, state),
                30, 30, TimeUnit.SECONDS);
        try {
            if (upload) {
                uploads.verify(task, lease);
            } else {
                packages.build(task, lease);
            }
        } catch (Exception e) {
            log.warn("File task {} interrupted", task, e);
            Timestamp retryAt = Timestamp.from(Instant.now().plusSeconds(15));
            if (!upload && PackageService.isTransient(e)) {
                int delayed = db.jdbc.update("UPDATE fc_download_task SET status='PENDING',processed=0,lease_token=NULL," +
                                "lease_until=?,error=?,updated_at=CURRENT_TIMESTAMP WHERE project_id=? AND id=? " +
                                "AND lease_token=? AND status='RUNNING' AND expires_at>CURRENT_TIMESTAMP " +
                                "AND lease_until>CURRENT_TIMESTAMP AND attempt_count<?",
                        retryAt, "存储服务暂时不可用，稍后自动重试", db.project, task, lease, packages.maxAttempts);
                if (delayed == 1) {
                    return;
                }
            }
            if (upload && !(e instanceof ApiException && ((ApiException) e).getStatus() == 422)) {
                // Storage outages keep confirmed parts and can be reclaimed after a short backoff.
                int delayed = db.jdbc.update("UPDATE fc_upload_task SET lease_token=NULL,lease_until=?,error=? " +
                        "WHERE id=? AND lease_token=? AND status='VERIFYING' AND expires_at>CURRENT_TIMESTAMP",
                        retryAt, "文件校验稍后重试", task, lease);
                if (delayed == 1) {
                    return;
                }
            }
            String message = upload ? "文件完整性校验失败，请重新上传" : PACKAGE_FAILED;
            String expiry = upload ? "" : " AND expires_at>CURRENT_TIMESTAMP AND lease_until>CURRENT_TIMESTAMP";
            db.jdbc.update("UPDATE " + table + " SET status='FAILED',error=?,lease_token=NULL,lease_until=NULL," +
                    "updated_at=CURRENT_TIMESTAMP WHERE project_id=? AND id=? AND lease_token=? AND status=?" + expiry,
                    message, db.project, task, lease, state);
        } finally {
            pulse.cancel(false);
        }
    }

    @Override public void destroy() {
        workers.shutdownNow();
        heartbeat.shutdownNow();
    }
}
