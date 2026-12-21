package com.filecenter.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Map;

/** Keys are private to the provider. All lengths and offsets are in bytes. */
public interface StorageProvider {
    String id();
    String type();
    Map<String, Object> status();

    /**
     * Whether independent parts may be stored temporarily and assembled after upload.
     * Append-only storage can override this to keep one file and write it sequentially.
     */
    default boolean supportsParallelUpload() {
        return true;
    }

    /**
     * Whether one HTTP request may append several consecutive parts for this provider.
     * Storage services without a batch protocol can opt out and use one request per part.
     */
    default boolean supportsBatchedAppend() {
        return true;
    }

    String put(InputStream input, long size, String extension);
    String begin(InputStream first, long size, String extension);
    void write(String key, long offset, InputStream part, long size);
    long size(String key);
    void readTo(String key, long offset, long length, OutputStream target) throws IOException;
    void delete(String key);
}
