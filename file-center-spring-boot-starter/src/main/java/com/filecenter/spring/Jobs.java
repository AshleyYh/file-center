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
        return db.jdbc.update("UPDATE " + table + " SET lease_until=? WHERE id=? AND lease_token=? AND status=?",
                until(), task, lease, state) == 1;
    }

    void run(boolean upload) {
        try {
            String table = upload ? "fc_upload_task" : PackageService.TASK;
            String state = upload ? "VERIFYING" : "RUNNING";
            String condition = "project_id=? AND " + (upload ? "status='VERIFYING'" : "status IN ('PENDING','RUNNING')") +
                    " AND (lease_until IS NULL OR lease_until<CURRENT_TIMESTAMP)";
            List<String> tasks = db.jdbc.queryForList("SELECT id FROM " + table + " WHERE " + condition +
                    " ORDER BY created_at LIMIT 5", String.class, db.project);
            for (String task : tasks) {
                String lease = id();
                int changed = db.jdbc.update("UPDATE " + table + " SET status=?,lease_token=?,lease_until=? " +
                        "WHERE id=? AND " + condition, state, lease, until(), task, db.project);
                if (changed != 0) {
                    execute(upload, table, state, task, lease);
                }
            }
        } catch (RuntimeException e) {
            log.error("File Center task dispatch failed", e);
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
            boolean retry = upload && !(e instanceof ApiException && ((ApiException) e).getStatus() == 422);
            String message = upload ? "文件完整性校验失败，请重新上传" : "附件打包失败，请核对文件后重试";
            if (retry) {
                // Storage outages keep confirmed parts and can be reclaimed after a short backoff.
                int delayed = db.jdbc.update("UPDATE fc_upload_task SET lease_token=NULL,lease_until=?,error=? " +
                        "WHERE id=? AND lease_token=? AND status='VERIFYING' AND expires_at>CURRENT_TIMESTAMP",
                        Timestamp.from(Instant.now().plusSeconds(15)), "文件校验稍后重试", task, lease);
                if (delayed == 1) {
                    return;
                }
            }
            db.jdbc.update("UPDATE " + table + " SET status='FAILED',error=?,lease_token=NULL,lease_until=NULL," +
                    "updated_at=CURRENT_TIMESTAMP WHERE id=? AND lease_token=? AND status=?", message, task, lease, state);
        } finally {
            pulse.cancel(false);
        }
    }

    @Override public void destroy() {
        workers.shutdownNow();
        heartbeat.shutdownNow();
    }
}
