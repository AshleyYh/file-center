package com.filecenter.spring;

import com.filecenter.core.ApiException;
import com.filecenter.core.Attachment;
import com.filecenter.core.FileIdentityProvider;
import com.filecenter.core.FilePermissionProvider;
import com.filecenter.core.StoredFile;
import com.filecenter.persistence.FileStore;
import com.filecenter.persistence.TicketStore;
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

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static com.filecenter.core.FileSupport.digest;
import static com.filecenter.core.FileSupport.hex;
import static com.filecenter.core.FileSupport.id;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.fail;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;

public class FileCenterBatchUploadTest implements FileIdentityProvider, FilePermissionProvider, TicketStore {
    private static final byte[] CONTENT = "0123456789".getBytes(StandardCharsets.UTF_8);

    private final MemoryStorage storage = new MemoryStorage();
    private final MockEnvironment env = new MockEnvironment()
            .withProperty("file-center.storage.default", "memory")
            .withProperty("file-center.upload.max-file-size", "100MB")
            .withProperty("file-center.upload.chunk-size", "4B")
            .withProperty("file-center.upload.chunk-threshold", "4B")
            .withProperty("file-center.upload.parts-per-request", "2");
    private String user = "owner";
    private boolean allowed = true;
    private JdbcTemplate jdbc;
    private FileCenter center;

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
        return new MockMultipartFile("files", "part-" + number,
                "application/octet-stream", Arrays.copyOfRange(CONTENT, start, Math.min(start + 4, CONTENT.length)));
    }

    private String init() {
        return (String) center.uploads.init(request()).get("uploadId");
    }

    private static void denied(int status, Runnable action) {
        try {
            action.run();
            fail("Expected HTTP " + status);
        } catch (ApiException e) {
            assertEquals(status, e.getStatus());
        }
    }

    @Test public void writesBatchInPartOrderAndKeepsConfirmedProgress() {
        String id = init();
        Map<String, Object> first = center.uploads.parts(id, 1, Arrays.asList(part(1), part(2)));
        assertEquals(8L, first.get("confirmedOffset"));
        assertEquals("01234567", new String(storage.bytes.values().iterator().next(), StandardCharsets.UTF_8));

        assertEquals(8L, center.uploads.parts(id, 1, Arrays.asList(part(1), part(2))).get("confirmedOffset"));
        assertEquals(2, storage.writes.get());
        center.uploads.parts(id, 2, Arrays.asList(part(2), part(3)));
        assertEquals(10L, center.uploads.complete(id).get("confirmedOffset"));
        assertEquals("0123456789", new String(storage.bytes.values().iterator().next(), StandardCharsets.UTF_8));
    }

    @Test public void rejectsInvalidBatchesBeforeWritingAndPreservesPermissions() {
        String id = init();
        denied(400, () -> center.uploads.parts(id, 1, Arrays.asList(part(1), part(2), part(3))));
        denied(400, () -> center.uploads.parts(id, 0, Collections.singletonList(part(1))));
        denied(400, () -> center.uploads.parts(id, 3, Arrays.asList(part(3), part(3))));
        denied(400, () -> center.uploads.parts(id, 1, Collections.emptyList()));
        assertEquals(0, storage.writes.get());
        assertEquals(0L, center.uploads.status(id).get("confirmedOffset"));

        allowed = false;
        denied(403, () -> center.uploads.parts(id, 1, Arrays.asList(part(1), part(2))));
        allowed = true;
        user = "another";
        denied(403, () -> center.uploads.parts(id, 1, Arrays.asList(part(1), part(2))));
        assertEquals(0, storage.writes.get());
    }

    @Test public void validatesEveryPartSizeBeforeStartingTheBatch() {
        String id = init();
        MockMultipartFile wrong = new MockMultipartFile("files", "wrong",
                "application/octet-stream", "123".getBytes(StandardCharsets.UTF_8));
        denied(422, () -> center.uploads.parts(id, 1, Arrays.asList(part(1), wrong)));
        assertEquals(0, storage.writes.get());
        assertEquals(0L, center.uploads.status(id).get("confirmedOffset"));
    }

    @Test public void exposesBatchLimitAndRejectsInvalidConfiguration() {
        assertEquals(2, center.clientConfig().get("batchUploadParts"));
        env.setProperty("file-center.upload.parts-per-request", "0");
        deniedSettings();
        env.setProperty("file-center.upload.parts-per-request", "51");
        deniedSettings();
    }

    @Test public void multipartControllerAcceptsRepeatedFilesInRequestOrder() throws Exception {
        String id = init();
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new FileCenterController(center))
                .setControllerAdvice(new FileCenterErrors())
                .addPlaceholderValue("file-center.api-prefix", "/web/file-center")
                .build();
        mvc.perform(multipart("/web/file-center/uploads/" + id + "/parts")
                        .file(part(1)).file(part(2)).param("startNumber", "1"))
                .andExpect(result -> assertEquals(200, result.getResponse().getStatus()));
        Map<String, Object> status = center.uploads.status(id);
        assertNotNull(status);
        assertEquals(8L, status.get("confirmedOffset"));
        assertEquals("01234567", new String(storage.bytes.values().iterator().next(), StandardCharsets.UTF_8));
    }

    private void deniedSettings() {
        try {
            new FileCenterSettings(env);
            fail("Expected invalid batch configuration");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }
    }
}
