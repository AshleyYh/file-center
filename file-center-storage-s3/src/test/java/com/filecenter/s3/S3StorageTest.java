package com.filecenter.s3;

import com.filecenter.core.ApiException;
import com.filecenter.core.StorageProvider;
import com.filecenter.core.StorageWriter;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.*;

public class S3StorageTest {
    private S3StubServer server;
    private StorageProvider storage;

    @Before
    public void setUp() throws Exception {
        server = new S3StubServer();
        storage = new S3StorageFactory().create("minio-main", server.options());
    }

    @After
    public void tearDown() {
        server.stop();
    }

    private static void denied(int status, Runnable work) {
        try {
            work.run();
            fail("Expected HTTP " + status);
        } catch (ApiException failure) {
            assertEquals(status, failure.getStatus());
        }
    }

    @Test
    public void declaresParallelStagedUploadsWithoutNativeAppend() {
        assertEquals("s3", storage.type());
        assertEquals("minio-main", storage.id());
        assertTrue(storage.supportsParallelUpload());
        assertFalse(storage.supportsBatchedAppend());
        assertFalse(storage.supportsSequentialAppend());
    }

    @Test
    public void putsReadsRangesAndReportsStatus() throws Exception {
        byte[] content = "0123456789".getBytes(StandardCharsets.UTF_8);
        String key = storage.put(new ByteArrayInputStream(content), content.length, "TXT");
        assertTrue(key.matches("[0-9a-f]{32}\\.txt"));
        assertEquals(content.length, storage.size(key));

        ByteArrayOutputStream range = new ByteArrayOutputStream();
        storage.readTo(key, 3, 4, range);
        assertEquals("3456", range.toString("UTF-8"));

        ByteArrayOutputStream empty = new ByteArrayOutputStream();
        storage.readTo(key, 0, 0, empty);
        assertEquals(0, empty.size());

        assertEquals(true, storage.status().get("available"));
        assertEquals(S3StubServer.BUCKET, storage.status().get("bucket"));

        storage.delete(key);
        storage.delete(key);
        denied(404, () -> storage.size(key));
        denied(404, () -> {
            try {
                storage.readTo(key, 0, 1, new ByteArrayOutputStream());
            } catch (java.io.IOException failure) {
                throw new AssertionError(failure);
            }
        });
    }

    @Test
    public void beginStoresCompleteSinglePartObjectAndWriteIsRejected() throws Exception {
        byte[] content = "single".getBytes(StandardCharsets.UTF_8);
        String key = storage.begin(new ByteArrayInputStream(content), content.length, "pdf");
        assertTrue(key.endsWith(".pdf"));
        assertEquals(content.length, storage.size(key));
        denied(409, () -> storage.write(key, content.length, new ByteArrayInputStream(content), content.length));
    }

    @Test
    public void mapsMissingObjectsAndStorageFailures() {
        denied(404, () -> storage.size("missing-key"));
        server.failStatus = 503;
        denied(503, () -> storage.size("missing-key"));
        denied(503, () -> storage.put(new ByteArrayInputStream(new byte[]{1}), 1, "bin"));
        assertFalse((Boolean) storage.status().get("available"));

        server.failStatus = 0;
        server.bucketAvailable = false;
        assertFalse((Boolean) storage.status().get("available"));
    }

    @Test
    public void rejectsInvalidRangesAndKeys() {
        byte[] content = "0123456789".getBytes(StandardCharsets.UTF_8);
        String key = storage.put(new ByteArrayInputStream(content), content.length, "bin");
        denied(416, () -> {
            try {
                storage.readTo(key, -1, 1, new ByteArrayOutputStream());
            } catch (java.io.IOException failure) {
                throw new AssertionError(failure);
            }
        });
        denied(404, () -> storage.size("../escape"));
        denied(404, () -> storage.size("/absolute"));
    }

    @Test
    public void streamsLargeObjectThroughNativeMultipartUpload() throws Exception {
        Map<String, String> options = new HashMap<>(server.options());
        options.put("prefix", "/uploads/");
        options.put("part-size", "5MB");
        StorageProvider multipart = new S3StorageFactory().create("minio-main", options);

        int partSize = 5 * 1024 * 1024;
        byte[] payload = new byte[partSize + 17];
        for (int index = 0; index < payload.length; index++) {
            payload[index] = (byte) (index % 251);
        }
        StorageWriter writer = multipart.openWriter("zip");
        writer.write(payload, 0, 1000);
        writer.write(payload, 1000, payload.length - 1000);
        String key = writer.finish();
        assertNotNull(key);
        assertTrue(key.startsWith("uploads/"));
        assertTrue(key.endsWith(".zip"));
        assertEquals(payload.length, multipart.size(key));
        assertArrayEquals(payload, server.objects.get(key));
        assertEquals(1, server.completeCalls.get());
        assertEquals(Arrays.asList(partSize, 17), server.uploadedPartSizes);

        ByteArrayOutputStream read = new ByteArrayOutputStream();
        multipart.readTo(key, partSize - 2, 6, read);
        assertArrayEquals(Arrays.copyOfRange(payload, partSize - 2, partSize + 4), read.toByteArray());
    }

    @Test
    public void smallWriterUsesSinglePutAndAbortDeletesPublishedObject() throws Exception {
        StorageWriter writer = storage.openWriter("zip");
        byte[] content = "PK-small".getBytes(StandardCharsets.UTF_8);
        writer.write(content, 0, content.length);
        String key = writer.finish();
        assertNotNull(key);
        assertArrayEquals(content, server.objects.get(key));
        assertEquals(0, server.completeCalls.get());

        writer.abort();
        assertFalse(server.objects.containsKey(key));
    }

    @Test
    public void abortDuringMultipartUploadDiscardsPartsWithoutPublishing() throws Exception {
        Map<String, String> options = new HashMap<>(server.options());
        options.put("part-size", "5MB");
        StorageProvider multipart = new S3StorageFactory().create("minio-main", options);
        StorageWriter writer = multipart.openWriter("zip");
        byte[] chunk = new byte[5 * 1024 * 1024];
        writer.write(chunk, 0, chunk.length);
        assertEquals(1, server.uploads.size());
        writer.abort();
        writer.abort();
        assertTrue(server.uploads.isEmpty());
        assertEquals(1, server.abortCalls.get());
        assertTrue(server.objects.isEmpty());
        assertEquals(0, server.completeCalls.get());
    }

    @Test
    public void factoryValidatesRequiredOptionsAndBounds() {
        IllegalArgumentException missing = assertThrows(IllegalArgumentException.class,
                () -> new S3StorageFactory().create("bad", new HashMap<>()));
        assertTrue(missing.getMessage().contains("endpoint"));

        Map<String, String> options = new HashMap<>(server.options());
        options.remove("bucket");
        assertThrows(IllegalArgumentException.class, () -> new S3StorageFactory().create("bad", options));

        Map<String, String> small = new HashMap<>(server.options());
        small.put("part-size", "1MB");
        assertThrows(IllegalArgumentException.class, () -> new S3StorageFactory().create("bad", small));

        Map<String, String> scheme = new HashMap<>(server.options());
        scheme.put("endpoint", "ftp://127.0.0.1:9000");
        assertThrows(IllegalArgumentException.class, () -> new S3StorageFactory().create("bad", scheme));
    }
}
