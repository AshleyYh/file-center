package com.filecenter.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.filecenter.core.*;
import com.filecenter.persistence.FileStore;
import com.filecenter.persistence.TicketStore;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StreamUtils;

import javax.sql.DataSource;
import java.io.ByteArrayInputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.ZipInputStream;

import static com.filecenter.core.FileSupport.*;
import static java.util.Collections.*;
import static org.junit.Assert.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

public class FileCenterTest implements FileIdentityProvider, FilePermissionProvider, TicketStore {
    private static final byte[] VIDEO = "0123456789".getBytes(StandardCharsets.UTF_8);
    private static final String BASE = "/web/file-center";
    private final MemoryStorage storage = new MemoryStorage();
    private final Map<String, String> tickets = new HashMap<>();
    private final List<Attachment> manifest = new ArrayList<>();
    private final MockEnvironment env = new MockEnvironment().withProperty("file-center.storage.default", "memory")
            .withProperty("file-center.upload.max-file-size", "100MB")
            .withProperty("file-center.upload.chunk-size", "4B").withProperty("file-center.upload.chunk-threshold", "4B");
    private String user = "owner";
    private String archiveName = "附件包.zip";
    private boolean allowed = true;
    private boolean allowPackages = true;
    private String deniedDownloadProblem;
    private String schema;
    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;
    private FileCenter first, second;
    private final List<Jobs> jobs = new ArrayList<>();
    private final List<FileCenter> nodes = new ArrayList<>();

    @Override public String currentUserId() { return user; }
    @Override public boolean hasPermission(String permission) { return "admin".equals(user); }
    @Override public boolean allowed(String actor, Action action, String scene, String business, String problem) {
        if (action == Action.DOWNLOAD && deniedDownloadProblem != null && deniedDownloadProblem.equals(problem)) return false;
        return allowed && "case".equals(business) && (action != Action.PACKAGE || allowPackages);
    }
    @Override public List<Attachment> attachments(String scene, String business) { return manifest; }
    @Override public String packageName(String scene, String business) { return archiveName; }
    @Override public StoredFile legacy(String scene, String business, String problem, String reference) {
        if (!"old".equals(reference)) throw new ApiException(404, "附件不存在");
        return new StoredFile("memory", reference, "历史视频.mp4");
    }
    @Override public void put(String key, String value, Duration ttl) {
        assertEquals(Duration.ofMinutes(10), ttl);
        tickets.put(key, value);
    }
    @Override public String get(String key) { return tickets.get(key); }

    @Before public void setup() {
        String pgPort = System.getenv("FILE_CENTER_TEST_PG_PORT");
        if (pgPort == null) {
            dataSource = new DriverManagerDataSource("jdbc:h2:mem:" + id() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        } else {
            dataSource = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:" + Integer.parseInt(pgPort) + "/postgres",
                    System.getenv("PGUSER"), System.getenv("PGPASSWORD"));
            schema = "fc_test_" + id();
            new JdbcTemplate(dataSource).execute("CREATE SCHEMA " + schema);
            dataSource.setSchema(schema);
        }
        String ddl = pgPort == null ? "mysql" : "postgresql";
        new ResourceDatabasePopulator(new ClassPathResource("file-center/" + ddl + ".sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        first = node();
        second = node();
    }

    @After public void stop() {
        jobs.forEach(Jobs::destroy);
        nodes.forEach(FileCenter::close);
        if (schema != null && jdbc != null) jdbc.execute("DROP SCHEMA " + schema + " CASCADE");
    }

    private FileCenter node() {
        FileCenterSettings settings = new FileCenterSettings(env);
        FileStore db = new FileStore(jdbc, new TransactionTemplate(new DataSourceTransactionManager(dataSource)), settings.project, true);
        StorageRegistry registry = new StorageRegistry(settings, emptyList(), singletonList(storage));
        FileCenter center = new FileCenter(new FileAccess(settings, db, registry, this, this), this);
        nodes.add(center);
        return center;
    }

    private Jobs worker(FileCenter center) {
        Jobs worker = new Jobs(center.access.db, center.uploads, center.packages, center.lifecycle);
        jobs.add(worker);
        return worker;
    }

    private UploadRequest request() {
        UploadRequest input = new UploadRequest();
        input.requestId = id();
        input.fileName = "现场 录像.mp4";
        input.size = VIDEO.length;
        input.sha256 = hex(digest().digest(VIDEO));
        input.scene = "audit";
        input.businessId = "case";
        input.problemId = "problem";
        return input;
    }

    private MockMultipartFile part(int number) {
        int start = (number - 1) * 4;
        return new MockMultipartFile("file", Arrays.copyOfRange(VIDEO, start, Math.min(start + 4, VIDEO.length)));
    }

    private static void denied(int status, Runnable work) {
        try {
            work.run();
            fail("Expected HTTP " + status);
        } catch (ApiException e) {
            assertEquals(status, e.getStatus());
        }
    }

    private String reference(Map<String, Object> task) {
        assertEquals("COMPLETED", task.get("status"));
        return (String) ((Map<?, ?>) task.get("file")).get("attAddr");
    }

    private String upload(UploadRequest input) {
        String id = (String) first.uploads.init(input).get("uploadId");
        for (int n = 1; n <= 3; n++) second.uploads.part(id, n, part(n), null);
        first.uploads.complete(id);
        worker(second).run(true);
        return reference(first.uploads.status(id));
    }

    private String ticket(String ref) {
        String path = (String) first.content.ticket("audit", "case", "problem", ref, "preview").get("path");
        return path.substring("/content/".length());
    }

    private MockHttpServletResponse read(String token, String method, String range) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(method, "/");
        if (range != null) request.addHeader("Range", range);
        MockHttpServletResponse result = new MockHttpServletResponse();
        second.content.redeem(token, second.packages, request, result);
        return result;
    }

    @Test public void crossNodeResumeIntegrityAndPlaybackBeforeAndAfterSaving() throws Exception {
        UploadRequest input = request();
        String id = (String) first.uploads.init(input).get("uploadId");
        denied(409, () -> second.uploads.part(id, 2, part(2), null));
        denied(422, () -> first.uploads.part(id, 1, part(1), "bad"));
        first.uploads.part(id, 1, part(1), null);
        assertEquals(4L, second.uploads.init(input).get("confirmedOffset"));
        second.uploads.part(id, 1, part(1), null);
        denied(409, () -> first.uploads.part(id, 1, part(2), null));
        denied(409, () -> second.uploads.complete(id));
        second.uploads.part(id, 2, part(2), null);
        first.uploads.part(id, 3, part(3), null);
        assertEquals(3, storage.writes.get());
        assertEquals("VERIFYING", second.uploads.complete(id).get("status"));
        worker(first).run(true);
        String ref = reference(second.uploads.complete(id));
        assertEquals(ref, reference(first.uploads.init(input)));
        String token = ticket(ref);
        user = "colleague";
        denied(403, () -> ticket(ref));
        user = "owner";
        denied(404, () -> first.syncAttachments("audit", "case", "another", emptyList(), singleton(ref)));
        first.syncAttachments("audit", "case", "problem", emptyList(), singleton(ref));
        user = "colleague";
        assertNotNull(ticket(ref));
        user = null;
        MockHttpServletResponse head = read(token, "HEAD", null);
        assertEquals(10, head.getContentLength());
        assertEquals(0, head.getContentAsByteArray().length);
        MockHttpServletResponse clip = read(token, "GET", "bytes=2-6");
        assertEquals(206, clip.getStatus());
        assertEquals("bytes 2-6/10", clip.getHeader("Content-Range"));
        assertEquals("video/mp4", clip.getContentType());
        assertEquals("23456", clip.getContentAsString());
        assertEquals(2L, storage.lastOffset);
        assertEquals(5L, storage.lastLength);
        assertEquals("89", read(token, "GET", "bytes=-2").getContentAsString());
        assertEquals("789", read(token, "GET", "bytes=7-").getContentAsString());
        assertEquals(416, read(token, "GET", "bytes=10-").getStatus());
        assertArrayEquals(VIDEO, read(token, "GET", null).getContentAsByteArray());
        tickets.clear();
        try {
            read(token, "GET", null);
            fail("expired token");
        } catch (ApiException e) {
            assertEquals(410, e.getStatus());
        }
    }

    @Test public void sameUserReuseOtherUserMustSendBytesAndSharedCopiesSurviveCleanup() {
        String original = upload(request());
        Map<String, Object> hit = second.uploads.init(request());
        assertFalse(hit.containsKey("instantHit"));
        String copy = reference(hit);
        assertNotEquals(original, copy);
        assertEquals(3, storage.writes.get());
        user = "second";
        String other = upload(request());
        assertEquals(6, storage.writes.get());
        assertEquals(Integer.valueOf(1), jdbc.queryForObject("SELECT COUNT(*) FROM fc_file_object", Integer.class));
        second.syncAttachments("audit", "case", "problem", emptyList(), singleton(other));
        user = "admin";
        first.trash(fileId(original));
        first.trash(fileId(copy));
        denied(409, () -> first.trash(fileId(other)));
        jdbc.update("UPDATE fc_file SET updated_at=? WHERE status='TRASH'", new java.sql.Timestamp(0));
        first.cleanup();
        assertEquals(1, storage.bytes.size());
        assertNotNull(ticket(other));
        first.syncAttachments("audit", "case", "problem", singleton(other), emptyList());
        jdbc.update("UPDATE fc_file SET updated_at=?", new java.sql.Timestamp(0));
        first.cleanup();
        assertTrue(storage.bytes.isEmpty());
    }

    @Test public void cancellationCorruptionAndResumeWithoutHash() {
        UploadRequest input = request();
        input.sha256 = null;
        String id = (String) first.uploads.init(input).get("uploadId");
        first.uploads.part(id, 1, part(1), null);
        assertEquals(id, second.uploads.init(input).get("uploadId"));
        user = "different";
        denied(403, () -> first.uploads.cancel(id, false));
        user = "owner";
        second.uploads.cancel(id, false);
        first.lifecycle.cleanup();
        assertTrue(storage.bytes.isEmpty());
        input = request();
        String newId = (String) first.uploads.init(input).get("uploadId");
        for (int n = 1; n <= 3; n++) first.uploads.part(newId, n, part(n), null);
        first.uploads.complete(newId);
        storage.bytes.values().iterator().next()[1] = 42;
        worker(second).run(true);
        assertEquals("FAILED", first.uploads.status(newId).get("status"));
        assertEquals(Integer.valueOf(0), jdbc.queryForObject("SELECT COUNT(*) FROM fc_file", Integer.class));
    }

    @Test public void streamedAndAsyncZipIncludeDistinctSameNameEntriesAndLegacyFiles() throws Exception {
        String ref = upload(request());
        manifest.add(new Attachment("problem", ref, "文件.mp4"));
        manifest.add(new Attachment("problem", reference(first.uploads.init(request())), "文件.mp4"));
        String small = (String) first.packages.create("audit", "case").get("taskId");
        assertArchive(small, 2);
        storage.bytes.put("old", VIDEO);
        assertEquals("01", read(ticket("old"), "GET", "bytes=0-1").getContentAsString());
        manifest.add(new Attachment("problem", "old", "../old.mp4"));
        env.setProperty("file-center.download.async-zip-threshold", "31B");
        Map<String, Object> mixed = node().packages.create("audit", "case");
        assertEquals("STREAM", mixed.get("mode"));
        assertEquals("COMPLETED", mixed.get("status"));
        assertEquals(30L, mixed.get("sourceBytes"));
        assertArchive((String) mixed.get("taskId"), 3);
        env.setProperty("file-center.download.async-zip-threshold", "30B");
        String big = (String) node().packages.create("audit", "case").get("taskId");
        assertEquals("PENDING", second.packages.status(big).get("status"));
        worker(second).run(false);
        assertEquals(100, first.packages.status(big).get("percent"));
        assertArchive(big, 3);
        manifest.remove(0);
        denied(409, () -> second.packages.ticket(big));
    }

    @Test public void asyncZipStreamsChunksDirectlyToStorageWithoutPuttingTheWholeArchive() throws Exception {
        legacyFile();
        env.setProperty("file-center.download.package-chunk-size", "16B");
        FileCenter center = node();
        String task = (String) center.packages.create("audit", "case", "ASYNC").get("taskId");
        int begins = storage.begins.get();
        int writes = storage.writes.get();
        int writers = storage.writers.get();
        int zipPuts = storage.zipPuts.get();

        worker(center).run(false);

        assertEquals("COMPLETED", center.packages.status(task).get("status"));
        assertEquals(1, storage.writers.get() - writers);
        assertEquals(1, storage.begins.get() - begins);
        assertTrue(storage.writes.get() > writes);
        assertEquals(zipPuts, storage.zipPuts.get());
        assertArchive(task, 1);
    }

    @Test public void directArchiveFailureDeletesPartialObjectAndRetries() throws Exception {
        legacyFile();
        env.setProperty("file-center.download.package-chunk-size", "16B");
        FileCenter center = node();
        Jobs worker = worker(center);
        String task = (String) center.packages.create("audit", "case", "ASYNC").get("taskId");
        storage.writeFailures = 1;

        worker.run(false);

        Map<String, Object> waiting = center.packages.status(task);
        assertEquals("PENDING", waiting.get("status"));
        assertEquals(1, waiting.get("attemptCount"));
        assertEquals(singleton("old"), storage.bytes.keySet());

        jdbc.update("UPDATE fc_download_task SET lease_until=? WHERE id=?", new Timestamp(0), task);
        worker.run(false);

        Map<String, Object> ready = center.packages.status(task);
        assertEquals("COMPLETED", ready.get("status"));
        assertEquals(2, ready.get("attemptCount"));
        assertArchive(task, 1);
    }

    private void legacyFile() {
        storage.bytes.put("old", VIDEO);
        manifest.add(new Attachment("problem", "old", "历史视频.mp4"));
    }

    @Test public void sharedLegacyAddressCannotHideRemovedOrUnauthorizedProblemsInAZip() {
        legacyFile();
        manifest.add(new Attachment("second", "old", "历史视频.mp4"));
        String taskId = (String) first.packages.create("audit", "case").get("taskId");
        Collections.reverse(manifest);
        assertNotNull(second.packages.ticket(taskId));
        deniedDownloadProblem = "second";
        denied(403, () -> second.packages.ticket(taskId));
        deniedDownloadProblem = null;
        manifest.set(0, new Attachment("substitute", "old", "历史视频.mp4"));
        denied(409, () -> second.packages.ticket(taskId));
        jdbc.update("UPDATE fc_download_item SET problem_id=NULL WHERE task_id=?", taskId);
        assertNotNull(second.packages.ticket(taskId));
        deniedDownloadProblem = "substitute";
        denied(403, () -> second.packages.ticket(taskId));
        manifest.remove(0);
        denied(409, () -> second.packages.ticket(taskId));
    }

    @Test public void autoDownloadReturnsATicketForSmallFilesAndPreparesOnlyTheSelectedLargeFile() throws Exception {
        String ref = upload(request());
        legacyFile();
        Map<String, String> body = new HashMap<>();
        body.put("scene", "audit");
        body.put("businessId", "case");
        body.put("problemId", "problem");
        body.put("fileUrl", ref);
        body.put("purpose", "download");
        body.put("mode", "AUTO");
        allowPackages = false;
        assertTrue(first.packages.downloadFile("audit", "case", "problem", ref).containsKey("path"));
        assertEquals(0L, first.packages.list(1, 10, "").get("total"));
        env.setProperty("file-center.download.async-zip-threshold", "10B");
        FileCenter center = node();
        int writes = storage.writes.get();
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new FileCenterController(center))
                .setControllerAdvice(new FileCenterErrors()).addPlaceholderValue("file-center.api-prefix", BASE).build();
        ObjectMapper json = new ObjectMapper();
        JsonNode created = json.readTree(mvc.perform(post(BASE + "/access-ticket").contentType("application/json")
                .content(json.writeValueAsBytes(body))).andReturn().getResponse().getContentAsByteArray()).get("data");
        String taskId = created.get("taskId").asText();
        assertEquals("FILE", created.get("kind").asText());
        assertEquals("ASYNC", created.get("mode").asText());
        assertEquals("PENDING", created.get("status").asText());
        assertEquals("现场 录像.mp4", created.get("fileName").asText());
        assertTrue(created.get("notice").asText().contains("文件较大"));
        assertFalse(created.has("path"));
        assertEquals(1L, center.packages.list(1, 10, "").get("total"));
        assertEquals(taskId, center.packages.retryFile(taskId).get("taskId"));
        denied(410, () -> second.packages.ticket(taskId));
        body.put("purpose", "preview");
        assertTrue(json.readTree(mvc.perform(post(BASE + "/access-ticket").contentType("application/json")
                .content(json.writeValueAsBytes(body))).andReturn().getResponse().getContentAsByteArray()).get("data").has("path"));
        body.remove("mode");
        body.put("purpose", "download");
        assertTrue(json.readTree(mvc.perform(post(BASE + "/access-ticket").contentType("application/json")
                .content(json.writeValueAsBytes(body))).andReturn().getResponse().getContentAsByteArray()).get("data").has("path"));
        worker(second).run(false);
        Map<String, Object> ready = center.packages.status(taskId);
        assertEquals("COMPLETED", ready.get("status"));
        assertEquals(100, ready.get("percent"));
        assertEquals(10L, ready.get("sizeBytes"));
        assertEquals(1, ready.get("processed"));
        assertEquals(writes, storage.writes.get());
        assertNull(jdbc.queryForObject("SELECT storage_key FROM fc_download_task WHERE id=?", String.class, taskId));
        user = "other";
        denied(403, () -> center.packages.retryFile(taskId));
        denied(403, () -> center.packages.ticket(taskId));
        user = "owner";
        allowed = false;
        assertEquals(0L, center.packages.list(1, 10, "").get("total"));
        denied(403, () -> center.packages.ticket(taskId));
        allowed = true;
        String token = center.packages.ticket(taskId).get("path").toString().substring("/content/".length());
        user = null;
        MockHttpServletResponse result = read(token, "GET", "bytes=3-5");
        assertEquals(206, result.getStatus());
        assertEquals("345", result.getContentAsString());
        assertTrue(result.getHeader("Content-Disposition").endsWith(".mp4"));
        user = "owner";
        jdbc.update("UPDATE fc_download_task SET expires_at=? WHERE id=?", new Timestamp(0), taskId);
        second.lifecycle.cleanup();
        assertEquals("EXPIRED", center.packages.status(taskId).get("status"));
        try {
            read(token, "GET", null);
            fail("Expected an expired download ticket");
        } catch (ApiException expired) {
            assertEquals(410, expired.getStatus());
        }
        assertArrayEquals(VIDEO, read(ticket(ref), "GET", null).getContentAsByteArray());
        JsonNode retry = json.readTree(mvc.perform(post(BASE + "/packages/" + taskId + "/retry"))
                .andReturn().getResponse().getContentAsByteArray()).get("data");
        assertEquals("FILE", retry.get("kind").asText());
        assertNotEquals(taskId, retry.get("taskId").asText());
        assertEquals(ref, jdbc.queryForObject("SELECT reference FROM fc_download_item WHERE task_id=?",
                String.class, retry.get("taskId").asText()));
        assertTrue(first.packages.retryFile(taskId).containsKey("path"));
    }

    @Test public void legacyFileWithUnknownSizeRecoversInBackgroundAndRespectsCancellation() throws Exception {
        legacyFile();
        storage.sizeFailures = 1;
        Map<String, Object> pending = first.packages.downloadFile("audit", "case", "problem", "old");
        String taskId = (String) pending.get("taskId");
        assertNull(pending.get("sourceBytes"));
        assertEquals("FILE", pending.get("kind"));
        worker(second).run(false);
        assertEquals(10L, first.packages.status(taskId).get("sourceBytes"));
        String token = first.packages.ticket(taskId).get("path").toString().substring("/content/".length());
        assertArrayEquals(VIDEO, read(token, "GET", null).getContentAsByteArray());
        storage.sizeFailures = 1;
        String cancelled = (String) first.packages.downloadFile("audit", "case", "problem", "old").get("taskId");
        first.packages.cancel(cancelled, false);
        worker(second).run(false);
        assertEquals("CANCELLED", first.packages.status(cancelled).get("status"));
        assertTrue(first.packages.retryFile(cancelled).containsKey("path"));
        assertEquals(singleton("old"), storage.bytes.keySet());
    }

    @Test public void stalledLegacySizeQueryIsCancelledAndRetriedByTheBackgroundWorker() throws Exception {
        legacyFile();
        CountDownLatch cancelled = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        storage.beforeSize = () -> {
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException timeout) {
                cancelled.countDown();
                Thread.currentThread().interrupt();
            }
        };
        Map<String, Object> task;
        try {
            task = first.packages.create("audit", "case");
            assertEquals("PENDING", task.get("status"));
            assertNull(task.get("sourceBytes"));
            assertTrue(cancelled.await(2, TimeUnit.SECONDS));
        } finally {
            storage.beforeSize = null;
            release.countDown();
        }
        worker(second).run(false);
        assertArchive((String) task.get("taskId"), 1);
    }

    @Test public void defersRemoteSizeQueriesOnceAZipRequiresBackgroundProcessing() throws Exception {
        String ref = upload(request());
        manifest.add(new Attachment("problem", ref, "new.mp4"));
        legacyFile();
        int initial = storage.sizeQueries.get();
        env.setProperty("file-center.download.async-zip-threshold", "10B");
        Map<String, Object> auto = node().packages.create("audit", "case");
        Map<String, Object> queued = first.packages.create("audit", "case", "ASYNC");
        assertEquals(initial, storage.sizeQueries.get());
        assertEquals("ASYNC", auto.get("mode"));
        assertTrue(auto.get("notice").toString().contains("文件较大"));
        assertNull(auto.get("sourceBytes"));
        assertNull(queued.get("sourceBytes"));
        worker(second).run(false);
        for (Map<String, Object> task : Arrays.asList(auto, queued)) {
            String taskId = (String) task.get("taskId");
            assertEquals(20L, first.packages.status(taskId).get("sourceBytes"));
            assertArchive(taskId, 2);
        }
    }

    @Test public void countsEveryEntryButLooksUpEachLegacyKeyOnceAndBackfillsUnknownSizes() {
        storage.bytes.put("old", VIDEO);
        for (int i = 0; i < 50; i++) {
            manifest.add(new Attachment("p" + i, "old", i + ".mp4"));
        }
        Map<String, Object> stream = first.packages.create("audit", "case");
        assertEquals("STREAM", stream.get("mode"));
        assertEquals(500L, stream.get("sourceBytes"));
        assertEquals(1, storage.sizeQueries.get());
        legacyFile();
        Map<String, Object> many = first.packages.create("audit", "case");
        assertEquals("STREAM", many.get("mode"));
        assertEquals(510L, many.get("sourceBytes"));
        assertEquals(2, storage.sizeQueries.get());

        manifest.clear();
        legacyFile();
        storage.sizeFailures = 1;
        Map<String, Object> unknown = first.packages.create("audit", "case");
        assertEquals("ASYNC", unknown.get("mode"));
        assertNull(unknown.get("sourceBytes"));
        worker(second).run(false);
        Map<String, Object> ready = first.packages.status((String) unknown.get("taskId"));
        assertEquals("COMPLETED", ready.get("status"));
        assertEquals(10L, ready.get("sourceBytes"));
        assertTrue((Long) ready.get("sizeBytes") > 0);
        storage.bytes.remove("old");
        denied(404, () -> first.packages.create("audit", "case"));
    }

    @Test public void explicitModeAndPersonalListUseTheSameHttpContract() throws Exception {
        legacyFile();
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new FileCenterController(first))
                .setControllerAdvice(new FileCenterErrors()).addPlaceholderValue("file-center.api-prefix", BASE).build();
        ObjectMapper json = new ObjectMapper();
        Map<String, String> request = new LinkedHashMap<>();
        request.put("scene", "audit");
        request.put("businessId", "case");
        request.put("mode", "ASYNC");
        byte[] data = mvc.perform(post(BASE + "/packages").contentType("application/json").content(json.writeValueAsBytes(request)))
                .andReturn().getResponse().getContentAsByteArray();
        JsonNode created = json.readTree(data).get("data");
        assertEquals("PENDING", created.get("status").asText());
        assertEquals("ASYNC", created.get("mode").asText());
        assertEquals("已转入后台打包，可在“我的下载任务”查看进度和下载", created.get("notice").asText());
        assertEquals("PACKAGE", created.get("kind").asText());
        assertEquals(3, created.get("maxAttempts").asInt());
        assertEquals(0, created.get("attemptCount").asInt());
        assertEquals(0, created.get("percent").asInt());
        assertEquals("case", created.get("businessId").asText());
        assertEquals("audit", created.get("scene").asText());
        assertFalse(created.has("storage_key"));
        assertFalse(created.has("lease_token"));
        JsonNode page = json.readTree(mvc.perform(MockMvcRequestBuilders.get(BASE + "/packages")
                .param("page", "1").param("size", "1").param("status", "PENDING"))
                .andReturn().getResponse().getContentAsByteArray()).get("data");
        assertEquals(1, page.get("total").asInt());
        assertEquals(created, page.at("/items/0"));
        JsonNode detail = json.readTree(mvc.perform(MockMvcRequestBuilders.get(BASE + "/packages/" + created.get("taskId").asText()))
                .andReturn().getResponse().getContentAsByteArray()).get("data");
        assertEquals(created, detail);
        denied(400, () -> first.packages.create("audit", "case", "STREAM"));
        env.setProperty("file-center.download.async-zip-enabled", "false");
        denied(400, () -> node().packages.create("audit", "case", "ASYNC"));
        assertEquals("STREAM", node().packages.create("audit", "case", "AUTO").get("mode"));
    }

    @Test public void listsOnlyCurrentProjectAndOwnerWithStablePagingAndExpiry() {
        legacyFile();
        String expired = (String) first.packages.create("audit", "case").get("taskId");
        String active = (String) first.packages.create("audit", "case", "ASYNC").get("taskId");
        jdbc.update("UPDATE fc_download_task SET created_at=?,expires_at=? WHERE id=?", new Timestamp(0), new Timestamp(0), expired);
        user = "another";
        second.packages.create("audit", "case");
        denied(403, () -> second.packages.status(active));
        denied(403, () -> second.packages.cancel(active, false));
        user = "owner";
        env.setProperty("file-center.project-id", "another");
        node().packages.create("audit", "case");
        Map<String, Object> page1 = first.packages.list(1, 1, "");
        assertEquals(2L, page1.get("total"));
        assertEquals(1, page1.get("page"));
        assertEquals(1, page1.get("size"));
        assertEquals(singletonList(first.packages.status(active)), page1.get("items"));
        Map<String, Object> previous = second.packages.status(expired);
        assertEquals(true, previous.get("expired"));
        assertEquals("EXPIRED", previous.get("status"));
        assertEquals(singletonList(previous), first.packages.list(2, 1, "").get("items"));
        assertEquals(singletonList(previous), second.packages.list(1, 20, "EXPIRED").get("items"));
        assertEquals(0L, first.packages.list(1, 20, "COMPLETED").get("total"));
        denied(410, () -> first.packages.ticket(expired));
        denied(400, () -> first.packages.list(0, 20, ""));
        denied(400, () -> first.packages.list(1, 20, "unknown"));
        env.setProperty("file-center.auth.enabled", "false");
        FileCenter anonymous = node();
        Map<String, Object> anonymousTask = anonymous.packages.create("audit", "case", "ASYNC");
        Map<String, Object> anonymousList = anonymous.packages.list(1, 20, "");
        assertEquals(1L, anonymousList.get("total"));
        assertEquals(singletonList(anonymousTask), anonymousList.get("items"));
    }

    @Test public void hidesPackageMetadataWhenBusinessPermissionIsRevoked() {
        legacyFile();
        String taskId = (String) first.packages.create("audit", "case", "ASYNC").get("taskId");
        allowed = false;
        Map<String, Object> list = first.packages.list(1, 20, "");
        assertEquals(0L, list.get("total"));
        assertTrue(((List<?>) list.get("items")).isEmpty());
        denied(403, () -> first.packages.status(taskId));
        denied(403, () -> first.packages.cancel(taskId, false));
        denied(403, () -> first.packages.ticket(taskId));
        allowed = true;
        assertEquals(1L, first.packages.list(1, 20, "").get("total"));
    }

    @Test public void pastDeadlineKeepsFailuresAndCancellationsDistinctFromExpiredPackages() {
        legacyFile();
        for (String status : Arrays.asList("CANCELLED", "FAILED", "RUNNING", "PENDING", "COMPLETED")) {
            String id = (String) first.packages.create("audit", "case", "ASYNC").get("taskId");
            jdbc.update("UPDATE fc_download_task SET status=?,expires_at=? WHERE id=?", status, new Timestamp(0), id);
            boolean expired = !"CANCELLED".equals(status) && !"FAILED".equals(status);
            Map<String, Object> task = second.packages.status(id);
            assertEquals(expired, task.get("expired"));
            assertEquals(expired ? "EXPIRED" : status, task.get("status"));
            assertEquals(expired ? 0L : 1L, first.packages.list(1, 20, status).get("total"));
        }
        assertEquals(3L, second.packages.list(1, 20, "EXPIRED").get("total"));
        worker(first).run(false);
        assertEquals(3L, second.packages.list(1, 20, "EXPIRED").get("total"));
        assertEquals(1L, second.packages.list(1, 20, "CANCELLED").get("total"));
        assertEquals(1L, second.packages.list(1, 20, "FAILED").get("total"));
    }

    @Test public void packageUpgradeCanBeRepeatedAndKeepsExistingTasksReadable() {
        org.junit.Assume.assumeNotNull(System.getenv("FILE_CENTER_TEST_PG_PORT"));
        jdbc.execute("DROP INDEX fc_package_owner");
        jdbc.execute("ALTER TABLE fc_download_item DROP COLUMN problem_id");
        for (String column : Arrays.asList("package_name", "package_mode", "source_bytes", "attempt_count")) {
            jdbc.execute("ALTER TABLE fc_download_task DROP COLUMN " + column);
        }
        for (String taskId : Arrays.asList("stream", "stored", "cleaned", "pending")) {
            jdbc.update("INSERT INTO fc_download_task(id,project_id,owner_id,scene,business_id,status,total,provider," +
                            "storage_key,size_bytes,created_at,updated_at,expires_at) VALUES(?,?,'owner','audit','case',?,1," +
                            "'memory',?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,?)", taskId, first.project(),
                    "pending".equals(taskId) ? "PENDING" : "COMPLETED", "stored".equals(taskId) ? "key" : null,
                    "cleaned".equals(taskId) ? 256L : 0L, new Timestamp(System.currentTimeMillis() + 60000));
        }
        ResourceDatabasePopulator upgrade = new ResourceDatabasePopulator(
                new ClassPathResource("file-center/postgresql-upgrade-packages.sql"));
        upgrade.execute(dataSource);
        upgrade.execute(dataSource);
        assertEquals(Integer.valueOf(4), jdbc.queryForObject(
                "SELECT COUNT(*) FROM fc_download_task WHERE package_mode IS NOT NULL", Integer.class));
        assertEquals(Integer.valueOf(1), jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns " +
                "WHERE table_schema=? AND table_name='fc_download_item' AND column_name='problem_id'", Integer.class, schema));
        assertEquals("fc_download_task", jdbc.queryForObject(
                "SELECT tablename FROM pg_indexes WHERE schemaname=? AND indexname='fc_package_owner'", String.class, schema));
        assertEquals("STREAM", first.packages.status("stream").get("mode"));
        for (String taskId : Arrays.asList("stored", "cleaned", "pending")) {
            Map<String, Object> task = first.packages.status(taskId);
            assertEquals("ASYNC", task.get("mode"));
            assertEquals("附件包.zip", task.get("fileName"));
            assertEquals(0, task.get("attemptCount"));
            assertNull(task.get("sourceBytes"));
        }
        assertEquals(4L, first.packages.list(1, 20, "").get("total"));
    }

    @Test public void parallelUploadUpgradePreservesSequentialPartsAndEnablesStagedUploads() throws Exception {
        org.junit.Assume.assumeNotNull(System.getenv("FILE_CENTER_TEST_PG_PORT"));
        UploadRequest input = request();
        String sequential = (String) first.uploads.init(input).get("uploadId");
        first.uploads.part(sequential, 1, part(1), null);
        List<String> indexes = Arrays.asList("fc_upload_object_key", "fc_upload_task_key", "fc_upload_part_key",
                "fc_download_task_key", "fc_download_item_key");
        for (String index : indexes) {
            jdbc.execute("DROP INDEX " + index);
        }
        jdbc.execute("ALTER TABLE fc_upload_part DROP COLUMN storage_key");

        ResourceDatabasePopulator upgrade = new ResourceDatabasePopulator(
                new ClassPathResource("file-center/postgresql-upgrade-parallel-uploads.sql"));
        upgrade.execute(dataSource);
        upgrade.execute(dataSource);
        List<String> restored = jdbc.queryForList("SELECT indexname FROM pg_indexes WHERE schemaname=?", String.class, schema);
        for (String index : indexes) {
            assertTrue("Missing index " + index, restored.contains(index));
        }
        assertNull(jdbc.queryForObject("SELECT storage_key FROM fc_upload_part WHERE upload_id=? AND part_number=1",
                String.class, sequential));
        Map<String, Object> resumed = second.uploads.init(input);
        assertEquals(sequential, resumed.get("uploadId"));
        assertEquals("SEQUENTIAL", resumed.get("uploadMode"));
        assertEquals(4L, resumed.get("confirmedOffset"));
        second.uploads.part(sequential, 2, part(2), null);
        second.uploads.part(sequential, 3, part(3), null);
        second.uploads.complete(sequential);
        worker(first).run(true);
        String original = reference(first.uploads.status(sequential));
        assertArrayEquals(VIDEO, read(ticket(original), "GET", null).getContentAsByteArray());

        user = "colleague";
        String staged = (String) second.uploads.init(request()).get("uploadId");
        Map<String, Object> tail = first.uploads.stagedPart(staged, 3, part(3), null);
        assertEquals("STAGED", tail.get("uploadMode"));
        assertEquals(singletonList(3), tail.get("uploadedParts"));
        assertEquals(0L, tail.get("confirmedOffset"));
        first.uploads.stagedPart(staged, 1, part(1), null);
        assertEquals(10L, second.uploads.stagedPart(staged, 2, part(2), null).get("confirmedOffset"));
        second.uploads.complete(staged);
        worker(second).run(true);
        String merged = reference(first.uploads.status(staged));
        assertArrayEquals(VIDEO, read(ticket(merged), "GET", null).getContentAsByteArray());
    }

    @Test public void keepsSanitizedArchiveNameAcrossStreamingAsyncTicketsAndLogs() throws Exception {
        legacyFile();
        archiveName = "现场/核查 附件.zip";
        String expected = "现场_核查 附件.zip";
        String stream = (String) first.packages.create("audit", "case").get("taskId");
        String async = (String) first.packages.create("audit", "case", "ASYNC").get("taskId");
        archiveName = "已更名.zip";
        worker(second).run(false);
        for (String id : Arrays.asList(stream, async)) {
            assertEquals(expected, second.packages.status(id).get("fileName"));
            String path = (String) first.packages.ticket(id).get("path");
            MockHttpServletResponse response = read(path.substring("/content/".length()), "GET", null);
            String encoded = URLEncoder.encode(expected, "UTF-8").replace("+", "%20");
            assertEquals("attachment; filename*=UTF-8''" + encoded, response.getHeader("Content-Disposition"));
            assertEquals(Integer.valueOf(2), jdbc.queryForObject(
                    "SELECT COUNT(*) FROM fc_operation_log WHERE target_id=? AND detail=?", Integer.class, id, expected));
        }
        archiveName = String.join("", nCopies(260, "案")) + ".zip";
        String name = (String) first.packages.create("audit", "case").get("fileName");
        assertEquals(250, name.length());
        assertTrue(name.endsWith(".zip"));
        archiveName = null;
        assertEquals("附件包.zip", first.packages.create("audit", "case").get("fileName"));
    }

    @Test public void retriesOnlyTransientPackageFailuresUpToConfiguredLimit() {
        legacyFile();
        env.setProperty("file-center.download.package-max-attempts", "2");
        FileCenter center = node();
        Jobs worker = worker(center);
        String id = (String) center.packages.create("audit", "case", "ASYNC").get("taskId");
        storage.readFailures = 5;
        worker.run(false);
        worker.run(false);
        Map<String, Object> waiting = center.packages.status(id);
        assertEquals("PENDING", waiting.get("status"));
        assertEquals(1, waiting.get("attemptCount"));
        assertEquals(2, waiting.get("maxAttempts"));
        assertEquals(4, storage.readFailures);
        jdbc.update("UPDATE fc_download_task SET lease_until=? WHERE id=?", new Timestamp(0), id);
        worker.run(false);
        worker.run(false);
        Map<String, Object> failed = center.packages.status(id);
        assertEquals("FAILED", failed.get("status"));
        assertEquals(2, failed.get("attemptCount"));
        assertEquals(3, storage.readFailures);

        String missing = (String) center.packages.create("audit", "case", "ASYNC").get("taskId");
        storage.bytes.remove("old");
        worker.run(false);
        assertEquals("FAILED", center.packages.status(missing).get("status"));
        assertEquals(1, center.packages.status(missing).get("attemptCount"));
    }

    @Test public void recoversFromTemporaryFailuresAndFencesExpiredOrExhaustedWorkers() {
        legacyFile();
        String retry = (String) first.packages.create("audit", "case", "ASYNC").get("taskId");
        storage.readFailures = 1;
        worker(first).run(false);
        jdbc.update("UPDATE fc_download_task SET lease_until=? WHERE id=?", new Timestamp(0), retry);
        String exhausted = (String) first.packages.create("audit", "case", "ASYNC").get("taskId");
        jdbc.update("UPDATE fc_download_task SET status='RUNNING',attempt_count=3,lease_token='stale',lease_until=? WHERE id=?",
                new Timestamp(0), exhausted);
        String expired = (String) first.packages.create("audit", "case", "ASYNC").get("taskId");
        jdbc.update("UPDATE fc_download_task SET expires_at=? WHERE id=?", new Timestamp(0), expired);
        worker(second).run(false);
        Map<String, Object> ready = second.packages.status(retry);
        assertEquals("COMPLETED", ready.get("status"));
        assertEquals(2, ready.get("attemptCount"));
        assertNull(ready.get("error"));
        assertEquals("FAILED", first.packages.status(exhausted).get("status"));
        assertEquals("EXPIRED", first.packages.status(expired).get("status"));
        assertEquals(0, first.packages.status(expired).get("attemptCount"));
        assertEquals(1, storage.begins.get());
        assertEquals(0, storage.zipPuts.get());
    }

    @Test public void cancellingAfterZipWriteDiscardsTheUnpublishedCopy() {
        legacyFile();
        String task = (String) first.packages.create("audit", "case", "ASYNC").get("taskId");
        storage.beforeSizeKey = key -> {
            if (!"old".equals(key)) second.packages.cancel(task, false);
        };
        worker(first).run(false);
        worker(second).run(false);
        Map<String, Object> cancelled = first.packages.status(task);
        assertEquals("CANCELLED", cancelled.get("status"));
        assertEquals(1, cancelled.get("attemptCount"));
        assertEquals(1, storage.begins.get());
        assertEquals(0, storage.zipPuts.get());
        assertEquals(singleton("old"), storage.bytes.keySet());
        assertEquals(Integer.valueOf(0), jdbc.queryForObject("SELECT COUNT(*) FROM fc_download_task " +
                "WHERE storage_key IS NOT NULL OR lease_token IS NOT NULL OR lease_until IS NOT NULL", Integer.class));
        storage.beforeSizeKey = null;
    }

    @Test public void staleWorkerCannotPublishAndExpiredArchiveIsReclaimedEvenWithAnIssuedTicket() throws Exception {
        legacyFile();
        String id = (String) first.packages.create("audit", "case", "ASYNC").get("taskId");
        storage.beforeSizeKey = key -> {
            if (!"old".equals(key)) {
                jdbc.update("UPDATE fc_download_task SET lease_until=? WHERE id=?", new Timestamp(0), id);
            }
        };
        worker(first).run(false);
        assertEquals(singleton("old"), storage.bytes.keySet());
        storage.beforeSizeKey = null;
        worker(second).run(false);
        assertEquals(2, first.packages.status(id).get("attemptCount"));
        assertEquals(2, storage.bytes.size());
        String path = (String) first.packages.ticket(id).get("path");
        jdbc.update("UPDATE fc_download_task SET expires_at=? WHERE id=?", new Timestamp(0), id);
        second.lifecycle.cleanup();
        assertEquals(singleton("old"), storage.bytes.keySet());
        assertEquals("EXPIRED", first.packages.status(id).get("status"));
        try {
            read(path.substring("/content/".length()), "GET", null);
            fail("Expired package ticket should no longer work");
        } catch (ApiException e) {
            assertEquals(410, e.getStatus());
        }
    }

    private void assertArchive(String id, int expected) throws Exception {
        String path = (String) first.packages.ticket(id).get("path");
        byte[] zip = read(path.substring("/content/".length()), "GET", null).getContentAsByteArray();
        try (ZipInputStream stream = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (int i = 0; i < expected; i++) {
                assertFalse(stream.getNextEntry().getName().contains("/"));
                assertArrayEquals(VIDEO, StreamUtils.copyToByteArray(stream));
            }
            assertNull(stream.getNextEntry());
        }
    }

    @Test public void twoWorkersCanRetryTheSamePartAndPublishOnlyOnce() throws Exception {
        String id = (String) first.uploads.init(request()).get("uploadId");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> one = pool.submit(() -> first.uploads.part(id, 1, part(1), null));
            Future<?> two = pool.submit(() -> second.uploads.part(id, 1, part(1), null));
            one.get(10, TimeUnit.SECONDS);
            two.get(10, TimeUnit.SECONDS);
            first.uploads.part(id, 2, part(2), null);
            second.uploads.part(id, 3, part(3), null);
            first.uploads.complete(id);
            Jobs worker1 = worker(first);
            Jobs worker2 = worker(second);
            Future<?> a = pool.submit(() -> worker1.run(true));
            Future<?> b = pool.submit(() -> worker2.run(true));
            a.get(10, TimeUnit.SECONDS);
            b.get(10, TimeUnit.SECONDS);
            assertEquals("COMPLETED", second.uploads.status(id).get("status"));
            assertEquals(3, storage.writes.get());
            assertEquals(Integer.valueOf(1), jdbc.queryForObject("SELECT COUNT(*) FROM fc_file", Integer.class));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test public void transientVerificationFailureKeepsTaskRetryable() {
        String id = (String) first.uploads.init(request()).get("uploadId");
        for (int n = 1; n <= 3; n++) {
            first.uploads.part(id, n, part(n), null);
        }
        first.uploads.complete(id);
        storage.readFailures = 1;
        Jobs worker = worker(second);
        worker.run(true);
        Map<String, Object> waiting = first.uploads.status(id);
        assertEquals("VERIFYING", waiting.get("status"));
        assertEquals("文件校验稍后重试", waiting.get("error"));

        jdbc.update("UPDATE fc_upload_task SET lease_until=? WHERE id=?", new java.sql.Timestamp(0), id);
        worker.run(true);
        assertEquals("COMPLETED", first.uploads.status(id).get("status"));
    }

    @Test public void deterministicStorageKeyIsNotScheduledAsARedundantCopy() {
        storage.fixedKey = true;
        upload(request());
        user = "second";
        String second = upload(request());
        assertEquals(1, storage.bytes.size());
        assertEquals(Integer.valueOf(0), jdbc.queryForObject(
                "SELECT COUNT(*) FROM fc_upload_task WHERE storage_key IS NOT NULL", Integer.class));
        assertNotNull(ticket(second));
    }

    @Test public void missingInstantCandidateDoesNotBlockANewUpload() throws Exception {
        upload(request());
        String key = jdbc.queryForObject("SELECT storage_key FROM fc_file_object", String.class);
        assertNotNull(storage.bytes.remove(key));
        Map<String, Object> task = first.uploads.init(request());
        assertEquals("UPLOADING", task.get("status"));
        String id = (String) task.get("uploadId");
        for (int n = 1; n <= 3; n++) {
            first.uploads.part(id, n, part(n), null);
        }
        first.uploads.complete(id);
        worker(second).run(true);
        assertEquals("COMPLETED", first.uploads.status(id).get("status"));
        String repaired = reference(first.uploads.status(id));
        assertArrayEquals(VIDEO, read(ticket(repaired), "GET", null).getContentAsByteArray());
        assertEquals(Integer.valueOf(0), jdbc.queryForObject(
                "SELECT COUNT(*) FROM fc_upload_task WHERE storage_key IS NOT NULL", Integer.class));
    }

    @Test public void storageSizeFailureDuringInstantCheckFallsBackToANewUpload() throws Exception {
        upload(request());
        storage.runtimeSizeFailures = 1;
        Map<String, Object> task = first.uploads.init(request());
        assertEquals("UPLOADING", task.get("status"));
        String id = (String) task.get("uploadId");
        for (int number = 1; number <= 3; number++) {
            first.uploads.part(id, number, part(number), null);
        }
        first.uploads.complete(id);
        worker(second).run(true);
        Map<String, Object> completed = first.uploads.status(id);
        assertEquals("COMPLETED", completed.get("status"));
        assertEquals(0, storage.runtimeSizeFailures);
        assertArrayEquals(VIDEO,
                read(ticket(reference(completed)), "GET", null).getContentAsByteArray());
    }

    @Test public void springMvcContractAndSwitches() throws Exception {
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new FileCenterController(first))
                .setControllerAdvice(new FileCenterErrors()).addPlaceholderValue("file-center.api-prefix", BASE).build();
        ObjectMapper json = new ObjectMapper();
        user = null;
        assertEquals(401, mvc.perform(MockMvcRequestBuilders.get(BASE + "/config")).andReturn().getResponse().getStatus());
        user = "owner";
        allowed = false;
        assertEquals(403, mvc.perform(post(BASE + "/uploads/init").contentType("application/json")
                .content(json.writeValueAsBytes(request()))).andReturn().getResponse().getStatus());
        allowed = true;
        MockHttpServletResponse response = mvc.perform(multipart(BASE + "/upload").file(part(1)).param("scene", "audit")
                .param("businessId", "case").param("problemId", "problem").param("fileName", "a.mp4")).andReturn().getResponse();
        String id = json.readTree(response.getContentAsByteArray()).at("/data/uploadId").asText();
        worker(second).run(true);
        byte[] status = mvc.perform(MockMvcRequestBuilders.get(BASE + "/uploads/" + id)).andReturn().getResponse().getContentAsByteArray();
        assertEquals("文件上传成功", json.readTree(status).get("message").asText());
        String fileId = json.readTree(status).at("/data/file/fileId").asText();
        MockHttpServletResponse preview = mvc.perform(MockMvcRequestBuilders.get(BASE + "/" + fileId + "/preview").header("Range", "bytes=0-1"))
                .andReturn().getResponse();
        assertEquals(206, preview.getStatus());
        assertEquals("01", preview.getContentAsString());
        assertEquals(0, mvc.perform(head(BASE + "/" + fileId + "/preview")).andReturn().getResponse().getContentAsByteArray().length);
        upload(request());
        env.setProperty("file-center.instant-upload.enabled", "false");
        assertEquals("UPLOADING", node().uploads.init(request()).get("status"));
        env.setProperty("file-center.auth.enabled", "false");
        user = null;
        assertFalse((Boolean) node().clientConfig().get("instantUploadEnabled"));
    }

    @Test public void starterFindsSelectedDatasourceAndCustomProvider() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            env.setProperty("file-center.data-source-bean", "shared");
            context.setEnvironment(env);
            context.registerBean("shared", DataSource.class, () -> dataSource);
            context.registerBean("secondary", DataSource.class, () -> new DriverManagerDataSource());
            context.getBeanFactory().registerSingleton("host", this);
            context.getBeanFactory().registerSingleton("backend", storage);
            context.register(FileCenterAutoConfiguration.class);
            context.refresh();
            assertSame(dataSource, context.getBean("fileCenterJdbcTemplate", JdbcTemplate.class).getDataSource());
            assertEquals("UPLOADING", context.getBean(FileCenter.class).uploads.init(request()).get("status"));
        }
    }

    @Test public void bindsNamedStorageProvidersAndDefaultsToUserInstantScope() {
        MockEnvironment custom = new MockEnvironment()
                .withProperty("file-center.storage.default", "fastdfs-main")
                .withProperty("file-center.storage.providers.fastdfs-main.type", "fastdfs")
                .withProperty("file-center.storage.providers.fastdfs-main.group", "${fsstore.bucket}")
                .withProperty("fsstore.bucket", "group1")
                .withProperty("file-center.upload.max-file-size", "100MB");
        FileCenterSettings settings = new FileCenterSettings(custom);
        assertTrue(settings.providers.containsKey("fastdfs-main"));
        assertEquals("fastdfs", settings.providers.get("fastdfs-main").get("type"));
        assertEquals("group1", settings.providers.get("fastdfs-main").get("group"));
        assertEquals(FileCenterSettings.Scope.USER, settings.instant);
        assertEquals(FileCenterSettings.Scope.PROJECT, settings.dedup);
    }

    @Test public void joinsTheHostTransactionForAttachmentBinding() {
        String ref = upload(request());
        TransactionTemplate host = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        try {
            host.execute(status -> {
                first.lifecycle.sync("audit", "case", "problem", emptyList(), singleton(ref));
                throw new IllegalStateException("rollback the business form");
            });
            fail("the host transaction should roll back");
        } catch (IllegalStateException expected) {
            assertEquals("rollback the business form", expected.getMessage());
        }
        assertEquals("UNBOUND", jdbc.queryForObject("SELECT status FROM fc_file WHERE id=?", String.class, com.filecenter.core.FileSupport.fileId(ref)));
        first.lifecycle.sync("audit", "case", "problem", emptyList(), singleton(ref));
        assertEquals("BOUND", jdbc.queryForObject("SELECT status FROM fc_file WHERE id=?", String.class, com.filecenter.core.FileSupport.fileId(ref)));
        first.syncAttachments("audit", "case", "problem", singleton(ref), emptyList());
        denied(404, () -> first.syncAttachments("audit", "case", "problem", emptyList(), singleton(ref)));
    }
}
