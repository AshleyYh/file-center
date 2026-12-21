package com.filecenter.fastdfs;

import com.filecenter.core.ApiException;
import com.github.tobato.fastdfs.domain.conn.Connection;
import com.github.tobato.fastdfs.domain.conn.ConnectionManager;
import com.github.tobato.fastdfs.domain.conn.FdfsConnectionPool;
import com.github.tobato.fastdfs.domain.conn.PooledConnectionFactory;
import com.github.tobato.fastdfs.domain.fdfs.FileInfo;
import com.github.tobato.fastdfs.domain.fdfs.StorageNode;
import com.github.tobato.fastdfs.domain.fdfs.StorageNodeInfo;
import com.github.tobato.fastdfs.domain.fdfs.StorePath;
import com.github.tobato.fastdfs.domain.proto.ErrorCodeConstants;
import com.github.tobato.fastdfs.domain.proto.ProtoHead;
import com.github.tobato.fastdfs.domain.proto.mapper.FdfsParamMapper;
import com.github.tobato.fastdfs.exception.FdfsIOException;
import com.github.tobato.fastdfs.service.DefaultAppendFileStorageClient;
import com.github.tobato.fastdfs.service.DefaultTrackerClient;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.Random;

import static com.github.tobato.fastdfs.domain.proto.CmdConstants.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;

public class FastDfsStorageTest {
    private static final String GROUP = "group1";
    private static final String PATH = "M00/A1/B2/attachment-001.pdf";
    private static final String KEY = GROUP + "/" + PATH;
    private static final long OFFSET = 4L * 1024 * 1024 * 1024;
    private static final byte[] PART = {1, 2, 3, 4, 5};
    private final Queue<ByteBuffer> requests = new ArrayDeque<>();
    private final Queue<InputStream> responses = new ArrayDeque<>();
    private FdfsConnectionPool pool;
    private FastDfsStorage storage;

    @Before
    public void setUp() {
        // Exercise the actual client, protocol encoder, callback and pool without opening sockets.
        pool = new FdfsConnectionPool(new PooledConnectionFactory() {
            @Override public Connection create(InetSocketAddress address) { return new MemoryConnection(); }
        });
        DefaultTrackerClient tracker = new DefaultTrackerClient() {
            @Override public StorageNode getStoreStorage(String group) {
                assertEquals(GROUP, group);
                return new StorageNode("127.0.0.1", 23000, (byte) 0);
            }
            @Override public StorageNodeInfo getFetchStorage(String group, String path) {
                assertEquals(GROUP, group);
                assertEquals(PATH, path);
                return new StorageNodeInfo("127.0.0.1", 23000);
            }
            @Override public StorageNodeInfo getUpdateStorage(String group, String path) {
                return getFetchStorage(group, path);
            }
        };
        DefaultAppendFileStorageClient client = new DefaultAppendFileStorageClient();
        client.setTrackerClientService(tracker);
        client.setConnectionManager(new ConnectionManager(pool));
        storage = new FastDfsStorage("main", GROUP, client, tracker);
    }

    @After
    public void tearDown() {
        pool.close();
    }

    @Test
    public void usesAppenderForResumableUploadsAndRegularFileForArchives() {
        assertFalse(storage.supportsParallelUpload());
        assertFalse(storage.supportsBatchedAppend());
        byte[] result = FdfsParamMapper.toByte(new StorePath(GROUP, PATH), UTF_8);
        reply(result);
        reply(result);
        assertEquals(KEY, storage.begin(new ByteArrayInputStream(PART), PART.length, "pdf"));
        assertEquals(KEY, storage.put(new ByteArrayInputStream(PART), PART.length, "pdf"));
        request(STORAGE_PROTO_CMD_UPLOAD_APPENDER_FILE);
        request(STORAGE_PROTO_CMD_UPLOAD_FILE);
    }

    @Test
    public void acceptsPartAlreadyCommittedAfterAReplyWasLost() {
        replySize(OFFSET);
        responses.add(new ByteArrayInputStream(new byte[0]));
        assertThrows(FdfsIOException.class, this::writePart);
        assertWriteAtOffset();
        assertEquals(1, pool.getDestroyedCount());

        replySize(OFFSET + PART.length);
        writePart();
        request(STORAGE_PROTO_CMD_QUERY_FILE_INFO);
        assertTrue(requests.isEmpty());
        assertEquals(1, pool.getNumIdle());
    }

    @Test
    public void refreshesConnectionWhenPostWriteSizeQueryFails() {
        replySize(OFFSET);
        reply(new byte[0]);
        responses.add(new ByteArrayInputStream(new byte[0]));
        replySize(OFFSET + PART.length);

        writePart();

        assertWriteAtOffset();
        request(STORAGE_PROTO_CMD_QUERY_FILE_INFO);
        request(STORAGE_PROTO_CMD_QUERY_FILE_INFO);
        assertEquals(1, pool.getDestroyedCount());
        assertEquals(1, pool.getNumIdle());
        assertEquals(0, pool.getNumActive());
    }

    @Test
    public void boundsSizeQueryRetriesBeforeReturningTheConnectionFailure() {
        replySize(OFFSET);
        reply(new byte[0]);
        responses.add(new ByteArrayInputStream(new byte[0]));
        responses.add(new ByteArrayInputStream(new byte[0]));

        assertThrows(FdfsIOException.class, this::writePart);

        assertWriteAtOffset();
        request(STORAGE_PROTO_CMD_QUERY_FILE_INFO);
        request(STORAGE_PROTO_CMD_QUERY_FILE_INFO);
        assertEquals(2, pool.getDestroyedCount());
        assertEquals(0, pool.getNumIdle());
        assertEquals(0, pool.getNumActive());
    }

    @Test
    public void rewritesPartialTailAndChecksStoredLengthBeforeAcknowledging() {
        replySize(OFFSET + 2);
        reply(new byte[0]);
        replySize(OFFSET + 3);
        assertEquals(503, assertThrows(ApiException.class, this::writePart).getStatus());
        assertWriteAtOffset();
        request(STORAGE_PROTO_CMD_QUERY_FILE_INFO);

        replySize(OFFSET + 3);
        reply(new byte[0]);
        replySize(OFFSET + PART.length);
        writePart();
        assertWriteAtOffset();
        request(STORAGE_PROTO_CMD_QUERY_FILE_INFO);
    }

    @Test
    public void rejectsGapsOrAnUnexpectedFollowingChunk() {
        for (long size : new long[]{OFFSET - 1, OFFSET + PART.length + 1}) {
            replySize(size);
            assertEquals(503, assertThrows(ApiException.class, this::writePart).getStatus());
            request(STORAGE_PROTO_CMD_QUERY_FILE_INFO);
            assertTrue(requests.isEmpty());
        }
    }

    @Test
    public void consumesExactlyTheRequestedRangeWhileConnectionIsBorrowed() throws Exception {
        byte[] content = new byte[128 * 1024 + 7];
        new Random(42).nextBytes(content);
        reply(content);
        ByteArrayOutputStream target = new ByteArrayOutputStream() {
            @Override public void write(byte[] bytes, int start, int count) {
                assertEquals(1, pool.getNumActive());
                super.write(bytes, start, count);
            }
            @Override public void close() { fail("Caller owns the output stream"); }
        };
        storage.readTo("/" + KEY, OFFSET, content.length, target);
        ByteBuffer range = request(STORAGE_PROTO_CMD_DOWNLOAD_FILE);
        assertEquals(OFFSET, range.getLong());
        assertEquals(content.length, range.getLong());
        assertArrayEquals(content, target.toByteArray());
        assertEquals(0, pool.getNumActive());
        assertEquals(1, pool.getNumIdle());

        replySize(OFFSET + content.length);
        assertEquals(OFFSET + content.length, storage.size(PATH));
        assertEquals(1, pool.getCreatedCount());
    }

    @Test
    public void rejectsShortAndOversizedResponsesBeforeReusingConnection() {
        for (int length : new int[]{PART.length - 1, PART.length + 1}) {
            reply(PART);
            ByteArrayOutputStream target = new ByteArrayOutputStream();
            assertThrows(FdfsIOException.class, () -> storage.readTo(KEY, 0, length, target));
            assertEquals(0, pool.getNumIdle());
            assertEquals(0, pool.getNumActive());
        }
    }

    @Test
    public void discardsConnectionWhenConsumerStopsMidDownload() {
        reply(new byte[128 * 1024]);
        IOException disconnected = new IOException("Client disconnected");
        OutputStream target = new OutputStream() {
            @Override public void write(int value) throws IOException { throw disconnected; }
        };
        FdfsIOException error = assertThrows(FdfsIOException.class,
                () -> storage.readTo(KEY, 0, 128 * 1024, target));
        assertSame(disconnected, error.getCause());
        assertEquals(1, pool.getDestroyedCount());
        assertEquals(0, pool.getNumActive());
    }

    @Test
    public void skipsEmptyReadsAndRejectsInvalidRangesOrKeysBeforeBorrowing() throws Exception {
        storage.readTo(KEY, 0, 0, new ByteArrayOutputStream());
        assertEquals(400, assertThrows(ApiException.class,
                () -> storage.write(KEY, -1, new ByteArrayInputStream(PART), PART.length)).getStatus());
        assertEquals(400, assertThrows(ApiException.class,
                () -> storage.write(KEY, Long.MAX_VALUE, new ByteArrayInputStream(PART), PART.length)).getStatus());
        assertEquals(416, assertThrows(ApiException.class,
                () -> storage.readTo(KEY, 1, -1, new ByteArrayOutputStream())).getStatus());
        assertEquals(404, assertThrows(ApiException.class, () -> storage.size("group2/" + PATH)).getStatus());
        assertEquals(0, pool.getBorrowedCount());
    }

    @Test
    public void identifiesTemporaryServiceErrorsDuringSizingReadingAndPackageUpload() {
        byte[] busy = new ProtoHead(0, FDFS_PROTO_CMD_RESP, ErrorCodeConstants.ERR_NO_EBUSY).toByte();
        responses.add(new ByteArrayInputStream(busy));
        responses.add(new ByteArrayInputStream(busy));
        responses.add(new ByteArrayInputStream(busy));
        assertEquals(503, assertThrows(ApiException.class, () -> storage.size(KEY)).getStatus());
        assertEquals(503, assertThrows(ApiException.class,
                () -> storage.readTo(KEY, 0, PART.length, new ByteArrayOutputStream())).getStatus());
        assertEquals(503, assertThrows(ApiException.class,
                () -> storage.put(new ByteArrayInputStream(PART), PART.length, "zip")).getStatus());
        assertEquals(3, pool.getDestroyedCount());
    }

    @Test
    public void mapsMissingFileToNotFoundAndAllowsRepeatedDeletion() {
        byte[] missing = new ProtoHead(0, FDFS_PROTO_CMD_RESP, (byte) 2).toByte();
        responses.add(new ByteArrayInputStream(missing));
        responses.add(new ByteArrayInputStream(missing));
        assertEquals(404, assertThrows(ApiException.class, () -> storage.size(KEY)).getStatus());
        storage.delete(KEY);
        request(STORAGE_PROTO_CMD_QUERY_FILE_INFO);
        request(STORAGE_PROTO_CMD_DELETE_FILE);
    }

    private void writePart() {
        storage.write(KEY, OFFSET, new ByteArrayInputStream(PART), PART.length);
    }

    private void assertWriteAtOffset() {
        request(STORAGE_PROTO_CMD_QUERY_FILE_INFO);
        ByteBuffer body = request(STORAGE_PROTO_CMD_MODIFY_FILE);
        assertEquals(PATH.length(), body.getLong());
        assertEquals(OFFSET, body.getLong());
        assertEquals(PART.length, body.getLong());
        byte[] path = new byte[PATH.length()];
        byte[] data = new byte[PART.length];
        body.get(path).get(data);
        assertArrayEquals(PATH.getBytes(UTF_8), path);
        assertArrayEquals(PART, data);
        assertFalse(body.hasRemaining());
    }

    private ByteBuffer request(byte command) {
        ByteBuffer message = requests.remove();
        long length = message.getLong();
        assertEquals(command, message.get());
        assertEquals(0, message.get());
        assertEquals(length, message.remaining());
        return message;
    }

    private void replySize(long size) {
        reply(FdfsParamMapper.toByte(new FileInfo("127.0.0.1", size, 0, 0), UTF_8));
    }

    private void reply(byte[] content) {
        byte[] header = new ProtoHead(content.length, FDFS_PROTO_CMD_RESP, (byte) 0).toByte();
        ByteBuffer response = ByteBuffer.allocate(header.length + content.length);
        response.put(header).put(content);
        responses.add(new ByteArrayInputStream(response.array()));
    }

    private final class MemoryConnection implements Connection {
        private final ByteArrayOutputStream request = new ByteArrayOutputStream();
        private boolean closed;

        @Override public void close() { closed = true; }
        @Override public boolean isClosed() { return closed; }
        @Override public boolean isValid() { return !closed; }
        @Override public Charset getCharset() { return UTF_8; }
        @Override public OutputStream getOutputStream() { return request; }

        @Override public InputStream getInputStream() {
            ByteBuffer message = ByteBuffer.wrap(request.toByteArray());
            request.reset();
            assertEquals("Body length for command " + message.get(8), message.getLong(0), message.remaining() - 10);
            requests.add(message);
            return responses.remove();
        }
    }
}
