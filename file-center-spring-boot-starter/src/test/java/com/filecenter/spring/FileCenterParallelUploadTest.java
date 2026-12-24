package com.filecenter.spring;

import com.filecenter.core.ApiException;
import com.filecenter.core.Attachment;
import com.filecenter.core.FileIdentityProvider;
import com.filecenter.core.FilePermissionProvider;
import com.filecenter.core.FilePermissionProvider.Action;
import com.filecenter.core.StoredFile;
import com.filecenter.persistence.FileStore;
import com.filecenter.persistence.TicketStore;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.filecenter.core.FileSupport.digest;
import static com.filecenter.core.FileSupport.hex;
import static com.filecenter.core.FileSupport.id;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;

public class FileCenterParallelUploadTest implements FileIdentityProvider, FilePermissionProvider, TicketStore {
    private static final byte[] CONTENT = "0123456789".getBytes(StandardCharsets.UTF_8);

    private final MemoryStorage storage = new MemoryStorage();
    private final MockEnvironment env = new MockEnvironment()
            .withProperty("file-center.storage.default", "memory")
            .withProperty("file-center.upload.max-file-size", "100MB")
            .withProperty("file-center.upload.chunk-size", "4B")
            .withProperty("file-center.upload.chunk-threshold", "4B")
            .withProperty("file-center.upload.max-concurrent-parts", "2");
    private String user = "owner";
    private boolean allowed = true;
    private JdbcTemplate jdbc;
    private FileCenter center;
    private Jobs worker;

    @Override public String currentUserId() { return user; }
    @Override public boolean hasPermission(String permission) { return "admin".equals(user); }
    @Override public boolean allowed(String actor, Action action, String scene, String business, String problem) {
        return allowed && "audit".equals(scene) && "case".equals(business);
    }
    @Override public List<Attachment> attachments(String scene, String business) { return Collections.emptyList(); }
    @Override public StoredFile legacy(String scene, String business, String problem, String reference) {
        throw new ApiException(404, "找不到附件");
    }
    @Override public void put(String key, String value, Duration ttl) { }
    @Override public String get(String key) { return null; }

    @Before public void setup() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + id() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("file-center/mysql.sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        FileCenterSettings settings = new FileCenterSettings(env);
        FileStore db = new FileStore(jdbc, new TransactionTemplate(new DataSourceTransactionManager(dataSource)),
                settings.project, true);
        StorageRegistry registry = new StorageRegistry(settings, Collections.emptyList(),
                Collections.singletonList(storage));
        center = new FileCenter(new FileAccess(settings, db, registry, this, this), this);
        worker = new Jobs(db, center.uploads, center.packages, center.lifecycle);
    }

    @After public void stop() {
        storage.afterPut = null;
        storage.fixedKey = false;
        worker.destroy();
    }

    private UploadRequest request() {
        UploadRequest input = new UploadRequest();
        input.requestId = id();
        input.fileName = "video.mp4";
        input.size = CONTENT.length;
        input.sha256 = hex(digest().digest(CONTENT));
        input.scene = "audit";
        input.businessId = "case";
        input.problemId = "problem";
        return input;
    }

    private MockMultipartFile part(int number) {
        int start = (number - 1) * 4;
        return new MockMultipartFile("file", "part-" + number, "application/octet-stream",
                Arrays.copyOfRange(CONTENT, start, Math.min(start + 4, CONTENT.length)));
    }

    private MockMultipartFile differentPart(int number) {
        byte[] bytes = "xxxx".getBytes(StandardCharsets.UTF_8);
        return new MockMultipartFile("file", "part-" + number, "application/octet-stream", bytes);
    }

    private String init() {
        return (String) center.uploads.init(request()).get("uploadId");
    }

    private static void denied(int status, Runnable work) {
        try {
            work.run();
            fail("Expected HTTP " + status);
        } catch (ApiException failure) {
            assertEquals(status, failure.getStatus());
        }
    }

    private String uploadStaged(UploadRequest input) {
        String uploadId = (String) center.uploads.init(input).get("uploadId");
        for (int number = 1; number <= 3; number++) {
            center.uploads.stagedPart(uploadId, number, part(number), null);
        }
        center.uploads.complete(uploadId);
        worker.run(true);
        assertEquals("COMPLETED", center.uploads.status(uploadId).get("status"));
        return (String) ((Map<?, ?>) center.uploads.status(uploadId).get("file")).get("attAddr");
    }

    private byte[] download(String reference) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        center.downloadTo("audit", "case", "problem", reference, output);
        return output.toByteArray();
    }

    @Test public void sequentialOnlyStorageAppendsOneFileAndRejectsStagedParts() throws Exception {
        storage.parallelUpload = false;
        storage.batchedAppend = false;
        Map<String, Object> initial = center.uploads.init(request());
        assertEquals("SEQUENTIAL", initial.get("uploadMode"));
        String uploadId = (String) initial.get("uploadId");

        denied(409, () -> center.uploads.stagedPart(uploadId, 1, part(1), null));
        denied(400, () -> center.uploads.parts(uploadId, 1, Arrays.asList(part(1), part(2))));

        Map<String, Object> first = center.uploads.part(uploadId, 1, part(1), null);
        assertEquals("SEQUENTIAL", first.get("uploadMode"));
        assertEquals(4L, first.get("confirmedOffset"));
        Map<String, Object> second = center.uploads.part(uploadId, 2, part(2), null);
        assertEquals("SEQUENTIAL", second.get("uploadMode"));
        assertEquals(8L, second.get("confirmedOffset"));
        Map<String, Object> last = center.uploads.part(uploadId, 3, part(3), null);
        assertEquals("SEQUENTIAL", last.get("uploadMode"));
        assertEquals(10L, last.get("confirmedOffset"));

        assertEquals("VERIFYING", center.uploads.complete(uploadId).get("status"));
        worker.run(true);

        Map<String, Object> completed = center.uploads.status(uploadId);
        assertEquals("COMPLETED", completed.get("status"));
        assertEquals("SEQUENTIAL", completed.get("uploadMode"));
        assertEquals(1, storage.bytes.size());
        assertEquals(3, storage.writes.get());
        String reference = (String) ((Map<?, ?>) completed.get("file")).get("attAddr");
        assertArrayEquals(CONTENT, download(reference));
    }

    @Test public void multiPartSequentialRequestsUseStagedObjectsWhenProviderCannotAppend() throws Exception {
        storage.sequentialAppend = false;
        storage.batchedAppend = false;
        String uploadId = init();
        assertEquals("AUTO", center.uploads.status(uploadId).get("uploadMode"));

        Map<String, Object> first = center.uploads.part(uploadId, 1, part(1), null);
        assertEquals("STAGED", first.get("uploadMode"));
        assertEquals(4L, first.get("confirmedOffset"));
        Map<String, Object> second = center.uploads.part(uploadId, 2, part(2), null);
        assertEquals(8L, second.get("confirmedOffset"));
        Map<String, Object> last = center.uploads.part(uploadId, 3, part(3), null);
        assertEquals(10L, last.get("confirmedOffset"));
        assertEquals(3, storage.bytes.size());

        assertEquals("VERIFYING", center.uploads.complete(uploadId).get("status"));
        worker.run(true);

        Map<String, Object> completed = center.uploads.status(uploadId);
        assertEquals("COMPLETED", completed.get("status"));
        assertEquals("STAGED", completed.get("uploadMode"));
        String reference = (String) ((Map<?, ?>) completed.get("file")).get("attAddr");
        assertArrayEquals(CONTENT, download(reference));
    }

    @Test public void singlePartSequentialRequestStillStoresCompleteObjectWithoutAppend() throws Exception {
        storage.sequentialAppend = false;
        UploadRequest input = request();
        input.fileName = "small.txt";
        input.size = 3;
        input.sha256 = hex(digest().digest("abc".getBytes(StandardCharsets.UTF_8)));
        String uploadId = (String) center.uploads.init(input).get("uploadId");
        MockMultipartFile file = new MockMultipartFile("file", "small.txt", "text/plain",
                "abc".getBytes(StandardCharsets.UTF_8));
        Map<String, Object> result = center.uploads.part(uploadId, 1, file, null);
        assertEquals(3L, result.get("confirmedOffset"));
        center.uploads.complete(uploadId);
        worker.run(true);
        assertEquals("COMPLETED", center.uploads.status(uploadId).get("status"));
        assertArrayEquals("abc".getBytes(StandardCharsets.UTF_8),
                download((String) ((Map<?, ?>) center.uploads.status(uploadId).get("file")).get("attAddr")));
    }

    @Test public void existingStagedUploadCanFinishAfterProviderDisablesParallelUpload() throws Exception {
        String uploadId = init();
        Map<String, Object> first = center.uploads.stagedPart(uploadId, 1, part(1), null);
        assertEquals("STAGED", first.get("uploadMode"));

        storage.parallelUpload = false;
        center.uploads.stagedPart(uploadId, 2, part(2), null);
        Map<String, Object> last = center.uploads.stagedPart(uploadId, 3, part(3), null);
        assertEquals("STAGED", last.get("uploadMode"));
        assertEquals(10L, last.get("confirmedOffset"));

        assertEquals("VERIFYING", center.uploads.complete(uploadId).get("status"));
        worker.run(true);

        Map<String, Object> completed = center.uploads.status(uploadId);
        assertEquals("COMPLETED", completed.get("status"));
        assertEquals("STAGED", completed.get("uploadMode"));
        String reference = (String) ((Map<?, ?>) completed.get("file")).get("attAddr");
        assertArrayEquals(CONTENT, download(reference));
    }

    @Test public void acceptsStagedPartsOutOfOrderMergesThemAndCleansOnlyPartCopies() throws Exception {
        String uploadId = init();
        Map<String, Object> initial = center.uploads.status(uploadId);
        assertEquals(Collections.emptyList(), initial.get("uploadedParts"));
        assertEquals(0L, initial.get("uploadedBytes"));
        assertEquals("AUTO", initial.get("uploadMode"));

        Map<String, Object> third = center.uploads.stagedPart(uploadId, 3, part(3), null);
        assertEquals(0L, third.get("confirmedOffset"));
        assertEquals(Collections.singletonList(3), third.get("uploadedParts"));
        assertEquals(2L, third.get("uploadedBytes"));
        assertEquals("STAGED", third.get("uploadMode"));

        Map<String, Object> first = center.uploads.stagedPart(uploadId, 1, part(1), null);
        assertEquals(4L, first.get("confirmedOffset"));
        assertEquals(Arrays.asList(1, 3), first.get("uploadedParts"));
        assertEquals(6L, first.get("uploadedBytes"));
        denied(409, () -> center.uploads.complete(uploadId));

        Map<String, Object> second = center.uploads.stagedPart(uploadId, 2, part(2), null);
        assertEquals(10L, second.get("confirmedOffset"));
        assertEquals(Arrays.asList(1, 2, 3), second.get("uploadedParts"));
        assertEquals(10L, second.get("uploadedBytes"));
        assertEquals("VERIFYING", center.uploads.complete(uploadId).get("status"));

        worker.run(true);
        Map<String, Object> completed = center.uploads.status(uploadId);
        assertEquals("COMPLETED", completed.get("status"));
        assertEquals("STAGED", completed.get("uploadMode"));
        String reference = (String) ((Map<?, ?>) completed.get("file")).get("attAddr");
        assertArrayEquals(CONTENT, download(reference));
        assertEquals(4, storage.bytes.size());

        center.lifecycle.cleanup();
        assertEquals(1, storage.bytes.size());
        assertArrayEquals(CONTENT, download(reference));
        assertEquals(Integer.valueOf(0), jdbc.queryForObject(
                "SELECT COUNT(*) FROM fc_upload_part WHERE storage_key IS NOT NULL", Integer.class));
        assertEquals(Integer.valueOf(3), jdbc.queryForObject(
                "SELECT COUNT(*) FROM fc_upload_part WHERE upload_id=?", Integer.class, uploadId));
    }

    @Test public void completedDedupTaskRetainsStagedUploadModeUntilItsCopiesAreCleaned() {
        uploadStaged(request());
        user = "second";
        String uploadId = (String) center.uploads.init(request()).get("uploadId");
        for (int number = 1; number <= 3; number++) {
            center.uploads.stagedPart(uploadId, number, part(number), null);
        }
        center.uploads.complete(uploadId);
        worker.run(true);

        Map<String, Object> completed = center.uploads.status(uploadId);
        assertEquals("COMPLETED", completed.get("status"));
        assertEquals("STAGED", completed.get("uploadMode"));
        assertNotNull(jdbc.queryForObject(
                "SELECT storage_key FROM fc_upload_task WHERE id=?", String.class, uploadId));
    }

    @Test public void retriesSamePartIdempotentlyRejectsChangesAndPreventsModeMixing() {
        String uploadId = init();
        center.uploads.stagedPart(uploadId, 1, part(1), null);
        assertEquals(1, storage.writes.get());
        Map<String, Object> retry = center.uploads.stagedPart(uploadId, 1, part(1), null);
        assertEquals(Collections.singletonList(1), retry.get("uploadedParts"));
        assertEquals(1, storage.writes.get());
        assertEquals(1, storage.bytes.size());

        denied(409, () -> center.uploads.stagedPart(uploadId, 1, differentPart(1), null));
        denied(422, () -> center.uploads.stagedPart(uploadId, 2, part(2), "bad"));
        denied(400, () -> center.uploads.stagedPart(uploadId, 0, part(1), null));
        denied(400, () -> center.uploads.stagedPart(uploadId, 4, part(3), null));
        assertEquals(1, storage.writes.get());

        user = "another";
        denied(403, () -> center.uploads.stagedPart(uploadId, 2, part(2), null));
        user = "owner";
        allowed = false;
        denied(403, () -> center.uploads.stagedPart(uploadId, 2, part(2), null));
        allowed = true;
        assertNotNull(center.uploads.status(uploadId));

        String serial = init();
        center.uploads.part(serial, 1, part(1), null);
        int writes = storage.writes.get();
        denied(409, () -> center.uploads.stagedPart(serial, 2, part(2), null));
        assertEquals(writes, storage.writes.get());

        String staged = init();
        center.uploads.stagedPart(staged, 1, part(1), null);
        writes = storage.writes.get();
        denied(409, () -> center.uploads.part(staged, 2, part(2), null));
        assertEquals(writes, storage.writes.get());
    }

    @Test public void resumesOutOfOrderBeforeTheFirstGapAndRejectsItWhenResumeIsDisabled() {
        UploadRequest input = request();
        String uploadId = (String) center.uploads.init(input).get("uploadId");
        center.uploads.stagedPart(uploadId, 3, part(3), null);

        Map<String, Object> resumed = center.uploads.init(input);
        assertEquals(uploadId, resumed.get("uploadId"));
        assertEquals(0L, resumed.get("confirmedOffset"));
        assertEquals(Collections.singletonList(3), resumed.get("uploadedParts"));
        assertEquals("STAGED", resumed.get("uploadMode"));

        env.setProperty("file-center.upload.resume-enabled", "false");
        FileCenterSettings settings = new FileCenterSettings(env);
        FileCenter noResume = new FileCenter(new FileAccess(settings, center.access.db, center.access.storage,
                this, this), this);
        denied(410, () -> noResume.uploads.init(input));
    }

    @Test public void aRetrySeesThePartCommittedWhileItWasHashing() {
        String uploadId = init();
        MockMultipartFile retry = new MockMultipartFile("file", Arrays.copyOf(CONTENT, 4)) {
            @Override public InputStream getInputStream() throws IOException {
                // Commit between the retry's initial task read and its duplicate-part check.
                center.uploads.stagedPart(uploadId, 1, part(1), null);
                return super.getInputStream();
            }
        };
        Map<String, Object> result = center.uploads.stagedPart(uploadId, 1, retry, null);
        assertEquals(4L, result.get("confirmedOffset"));
        assertEquals(Collections.singletonList(1), result.get("uploadedParts"));
        assertEquals(1, storage.writes.get());
    }

    @Test public void concurrentRetriesOfOnePartKeepOneCopyAndOneConfirmation() throws Exception {
        String uploadId = init();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            java.util.concurrent.Callable<Map<String, Object>> upload =
                    () -> {
                        start.await(5, TimeUnit.SECONDS);
                        return center.uploads.stagedPart(uploadId, 1, part(1), null);
                    };
            Future<Map<String, Object>> one = pool.submit(upload);
            Future<Map<String, Object>> two = pool.submit(upload);
            start.countDown();
            assertEquals(4L, one.get(10, TimeUnit.SECONDS).get("confirmedOffset"));
            assertEquals(4L, two.get(10, TimeUnit.SECONDS).get("confirmedOffset"));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, storage.bytes.size());
        assertEquals(Integer.valueOf(1), jdbc.queryForObject(
                "SELECT COUNT(*) FROM fc_upload_part WHERE upload_id=?", Integer.class, uploadId));
    }

    @Test public void differentStagedPartsWriteToStorageConcurrentlyOutsideTheTaskLock() throws Exception {
        String uploadId = init();
        CountDownLatch bothWriting = new CountDownLatch(2);
        AtomicBoolean concurrent = new AtomicBoolean();
        storage.afterPut = () -> {
            bothWriting.countDown();
            try {
                concurrent.set(bothWriting.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
            }
        };
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Map<String, Object>> first = pool.submit(() -> center.uploads.stagedPart(uploadId, 1, part(1), null));
            Future<Map<String, Object>> second = pool.submit(() -> center.uploads.stagedPart(uploadId, 2, part(2), null));
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
            assertTrue(concurrent.get());
            assertEquals(Arrays.asList(1, 2),
                    center.uploads.status(uploadId).get("uploadedParts"));
        } finally {
            storage.afterPut = null;
            pool.shutdownNow();
        }
    }

    @Test public void deterministicKeyForConcurrentDuplicatePartIsNotDeletedWhileStillReferenced() throws Exception {
        storage.fixedKey = true;
        String uploadId = init();
        CountDownLatch bothWriting = new CountDownLatch(2);
        storage.afterPut = () -> {
            bothWriting.countDown();
            try {
                bothWriting.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
            }
        };
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Map<String, Object>> first = pool.submit(() -> center.uploads.stagedPart(uploadId, 1, part(1), null));
            Future<Map<String, Object>> second = pool.submit(() -> center.uploads.stagedPart(uploadId, 1, part(1), null));
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
        } finally {
            storage.afterPut = null;
            pool.shutdownNow();
        }
        String key = jdbc.queryForObject(
                "SELECT storage_key FROM fc_upload_part WHERE upload_id=? AND part_number=1", String.class, uploadId);
        assertEquals("fixed-key", key);
        assertTrue(storage.bytes.containsKey(key));
        assertArrayEquals(Arrays.copyOfRange(CONTENT, 0, 4), storage.bytes.get(key));
    }

    private String stageSinglePartWithFixedKey(byte[] content) {
        storage.fixedKey = true;
        UploadRequest input = request();
        input.size = content.length;
        input.sha256 = hex(digest().digest(content));
        String uploadId = (String) center.uploads.init(input).get("uploadId");
        MockMultipartFile single = new MockMultipartFile(
                "file", "video.mp4", "application/octet-stream", content);
        center.uploads.stagedPart(uploadId, 1, single, null);
        center.uploads.complete(uploadId);
        return uploadId;
    }

    @Test public void losingThePublishLeasePreservesTheSharedPartForTheNextWorker() throws Exception {
        byte[] content = Arrays.copyOf(CONTENT, 4);
        String uploadId = stageSinglePartWithFixedKey(content);
        storage.afterPut = () -> jdbc.update("UPDATE fc_upload_task SET lease_until=? WHERE id=?",
                new Timestamp(0), uploadId);
        worker.run(true);
        storage.afterPut = null;
        assertEquals("VERIFYING", center.uploads.status(uploadId).get("status"));
        assertArrayEquals(content, storage.bytes.get("fixed-key"));

        worker.run(true);
        Map<String, Object> completed = center.uploads.status(uploadId);
        assertEquals("COMPLETED", completed.get("status"));
        String reference = (String) ((Map<?, ?>) completed.get("file")).get("attAddr");
        assertArrayEquals(content, download(reference));
    }

    @Test public void deterministicFinalKeyIsKeptWhenItAlsoContainsTheOnlyStagedPart() throws Exception {
        byte[] content = Arrays.copyOf(CONTENT, 4);
        String uploadId = stageSinglePartWithFixedKey(content);
        worker.run(true);

        Map<String, Object> completed = center.uploads.status(uploadId);
        assertEquals("COMPLETED", completed.get("status"));
        String reference = (String) ((Map<?, ?>) completed.get("file")).get("attAddr");
        center.lifecycle.cleanup();
        assertEquals(1, storage.bytes.size());
        assertArrayEquals(content, download(reference));
        assertEquals(Integer.valueOf(0), jdbc.queryForObject(
                "SELECT COUNT(*) FROM fc_upload_part WHERE upload_id=? AND storage_key IS NOT NULL",
                Integer.class, uploadId));
    }

    @Test public void rollbackCleanupPreservesReferencedKeysAndStillDeletesOrphans() {
        storage.fixedKey = true;
        String uploadId = init();
        center.uploads.stagedPart(uploadId, 1, part(1), null);

        denied(409, () -> center.access.db.tx(() -> {
            UploadService.discardOnRollback(center.access.db, storage, "fixed-key");
            throw new ApiException(409, "force rollback");
        }));
        assertTrue(storage.bytes.containsKey("fixed-key"));

        storage.bytes.put("orphan-key", "orphan".getBytes(StandardCharsets.UTF_8));
        denied(409, () -> center.access.db.tx(() -> {
            UploadService.discardOnRollback(center.access.db, storage, "orphan-key");
            throw new ApiException(409, "force rollback");
        }));
        assertFalse(storage.bytes.containsKey("orphan-key"));
    }

    @Test public void cancellationOrLeaseLossAfterMergeNeverPublishesAndStagedCopiesRemainReclaimable() throws Exception {
        UploadRequest cancelledInput = request();
        String cancelled = (String) center.uploads.init(cancelledInput).get("uploadId");
        for (int number = 1; number <= 3; number++) {
            center.uploads.stagedPart(cancelled, number, part(number), null);
        }
        center.uploads.complete(cancelled);
        storage.afterPut = () -> center.uploads.cancel(cancelled, false);
        worker.run(true);
        storage.afterPut = null;
        assertEquals("CANCELLED", center.uploads.status(cancelled).get("status"));
        assertEquals(Integer.valueOf(0), jdbc.queryForObject("SELECT COUNT(*) FROM fc_file", Integer.class));
        assertEquals(3, storage.bytes.size());
        center.lifecycle.cleanup();
        assertTrue(storage.bytes.isEmpty());

        UploadRequest fencedInput = request();
        String fenced = (String) center.uploads.init(fencedInput).get("uploadId");
        for (int number = 1; number <= 3; number++) {
            center.uploads.stagedPart(fenced, number, part(number), null);
        }
        center.uploads.complete(fenced);
        storage.afterPut = () -> jdbc.update("UPDATE fc_upload_task SET lease_token='stolen' WHERE id=?", fenced);
        worker.run(true);
        storage.afterPut = null;
        assertEquals("VERIFYING", center.uploads.status(fenced).get("status"));
        assertEquals(Integer.valueOf(0), jdbc.queryForObject("SELECT COUNT(*) FROM fc_file", Integer.class));
        assertEquals(3, storage.bytes.size());

        jdbc.update("UPDATE fc_upload_task SET lease_until=? WHERE id=?", new Timestamp(0), fenced);
        worker.run(true);
        Map<String, Object> completed = center.uploads.status(fenced);
        assertEquals("COMPLETED", completed.get("status"));
        String reference = (String) ((Map<?, ?>) completed.get("file")).get("attAddr");
        assertArrayEquals(CONTENT, download(reference));
    }

    @Test public void corruptOrMissingStagedPartFailsPermanentlyAndCleanupKeepsNoPartialObjects() {
        String corrupt = init();
        for (int number = 1; number <= 3; number++) {
            center.uploads.stagedPart(corrupt, number, part(number), null);
        }
        center.uploads.complete(corrupt);
        String key = jdbc.queryForObject(
                "SELECT storage_key FROM fc_upload_part WHERE upload_id=? AND part_number=2", String.class, corrupt);
        storage.bytes.put(key, "xxxx".getBytes(StandardCharsets.UTF_8));
        worker.run(true);
        Map<String, Object> failed = center.uploads.status(corrupt);
        assertEquals("FAILED", failed.get("status"));
        assertEquals("文件完整性校验失败，请重新上传", failed.get("error"));
        assertEquals(Integer.valueOf(0), jdbc.queryForObject("SELECT COUNT(*) FROM fc_file", Integer.class));
        assertEquals(3, storage.bytes.size());
        center.lifecycle.cleanup();
        assertTrue(storage.bytes.isEmpty());

        String missing = init();
        for (int number = 1; number <= 3; number++) {
            center.uploads.stagedPart(missing, number, part(number), null);
        }
        center.uploads.complete(missing);
        String missingKey = jdbc.queryForObject(
                "SELECT storage_key FROM fc_upload_part WHERE upload_id=? AND part_number=1", String.class, missing);
        storage.bytes.remove(missingKey);
        worker.run(true);
        assertEquals("FAILED", center.uploads.status(missing).get("status"));
        assertEquals(Integer.valueOf(0), jdbc.queryForObject("SELECT COUNT(*) FROM fc_file", Integer.class));
        center.lifecycle.cleanup();
        assertTrue(storage.bytes.isEmpty());
    }

    @Test public void controllerAndConfigExposeParallelStagedUpload() throws Exception {
        assertEquals(2, center.clientConfig().get("parallelUploadParts"));
        String uploadId = init();
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new FileCenterController(center))
                .setControllerAdvice(new FileCenterErrors())
                .addPlaceholderValue("file-center.api-prefix", "/web/file-center")
                .build();
        mvc.perform(multipart("/web/file-center/uploads/" + uploadId + "/staged-parts/1").file(part(1)))
                .andExpect(result -> assertEquals(200, result.getResponse().getStatus()));
        assertEquals(Collections.singletonList(1), center.uploads.status(uploadId).get("uploadedParts"));

        for (String invalid : Arrays.asList("0", "51")) {
            MockEnvironment bad = new MockEnvironment()
                    .withProperty("file-center.upload.max-concurrent-parts", invalid);
            try {
                new FileCenterSettings(bad);
                fail("Expected invalid parallel part configuration");
            } catch (IllegalArgumentException expected) {
                assertFalse(expected.getMessage().isEmpty());
            }
        }
    }
}
