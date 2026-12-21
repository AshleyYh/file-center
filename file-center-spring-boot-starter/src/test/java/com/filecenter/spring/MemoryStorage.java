package com.filecenter.spring;

import com.filecenter.core.ApiException;
import com.filecenter.core.FileSupport;
import com.filecenter.core.StorageProvider;
import org.springframework.util.StreamUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;

final class MemoryStorage implements StorageProvider {
    final Map<String, byte[]> bytes = new ConcurrentHashMap<>();
    final AtomicInteger writes = new AtomicInteger();
    final AtomicInteger sizeQueries = new AtomicInteger();
    long lastOffset;
    long lastLength;
    volatile int readFailures;
    volatile int sizeFailures;
    volatile int runtimeSizeFailures;
    volatile Runnable beforeSize;
    volatile Runnable afterZipPut;
    volatile Runnable afterPut;
    volatile boolean fixedKey;
    volatile boolean parallelUpload = true;
    volatile boolean batchedAppend = true;

    @Override public String id() { return "memory"; }
    @Override public String type() { return "test"; }
    @Override public boolean supportsParallelUpload() { return parallelUpload; }
    @Override public boolean supportsBatchedAppend() { return batchedAppend; }
    @Override public Map<String, Object> status() { return Collections.singletonMap("available", true); }
    @Override public long size(String key) {
        sizeQueries.incrementAndGet();
        Runnable hook = beforeSize;
        if (hook != null) hook.run();
        if (runtimeSizeFailures > 0) {
            runtimeSizeFailures--;
            throw new IllegalStateException("FastDFS connection failed while reading response");
        }
        if (sizeFailures > 0) {
            sizeFailures--;
            throw new ApiException(503, "存储暂时不可用");
        }
        byte[] data = bytes.get(key);
        if (data == null) {
            throw new ApiException(404, "文件不存在");
        }
        return data.length;
    }
    @Override public void delete(String key) { bytes.remove(key); }

    @Override
    public String put(InputStream input, long size, String extension) {
        String key = fixedKey ? "fixed-key" : FileSupport.id();
        bytes.put(key, new byte[0]);
        write(key, 0, input, size);
        if (afterPut != null) {
            afterPut.run();
        }
        if ("zip".equals(extension) && afterZipPut != null) {
            afterZipPut.run();
        }
        return key;
    }

    @Override
    public String begin(InputStream input, long size, String extension) {
        return put(input, size, extension);
    }

    @Override
    public void write(String key, long offset, InputStream input, long size) {
        try {
            byte[] part = StreamUtils.copyToByteArray(input);
            assertEquals(size, part.length);
            byte[] data = Arrays.copyOf(bytes.get(key), (int) (offset + size));
            System.arraycopy(part, 0, data, (int) offset, part.length);
            writes.incrementAndGet();
            bytes.put(key, data);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void readTo(String key, long offset, long length, OutputStream out) throws IOException {
        lastOffset = offset;
        lastLength = length;
        if (readFailures > 0) {
            readFailures--;
            throw new IOException("temporary read failure");
        }
        out.write(bytes.get(key), (int) offset, (int) length);
    }
}
