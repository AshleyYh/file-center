package com.filecenter.spring;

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
import java.nio.charset.StandardCharsets;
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
    private boolean allowed = true;
    private String schema;
    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;
    private FileCenter first, second;
    private final List<Jobs> jobs = new ArrayList<>();

    @Override public String currentUserId() { return user; }
    @Override public boolean hasPermission(String permission) { return "admin".equals(user); }
    @Override public boolean allowed(String actor, Action action, String scene, String business, String problem) {
        return allowed && "case".equals(business);
    }
    @Override public List<Attachment> attachments(String scene, String business) { return manifest; }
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
        if (schema != null && jdbc != null) jdbc.execute("DROP SCHEMA " + schema + " CASCADE");
    }

    private FileCenter node() {
        FileCenterSettings settings = new FileCenterSettings(env);
        FileStore db = new FileStore(jdbc, new TransactionTemplate(new DataSourceTransactionManager(dataSource)), settings.project, true);
        StorageRegistry registry = new StorageRegistry(settings, emptyList(), singletonList(storage));
        return new FileCenter(new FileAccess(settings, db, registry, this, this), this);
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
        String big = (String) first.packages.create("audit", "case").get("taskId");
        assertEquals("PENDING", second.packages.status(big).get("status"));
        worker(second).run(false);
        assertArchive(big, 3);
        manifest.remove(0);
        denied(409, () -> second.packages.ticket(big));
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
