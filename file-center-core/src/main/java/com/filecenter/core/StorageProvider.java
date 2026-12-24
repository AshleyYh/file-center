package com.filecenter.core;

import java.io.ByteArrayInputStream;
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

    /**
     * Whether {@link #begin} and {@link #write} may extend an object across requests.
     * Object stores without native append can override this so multi-part uploads use staged
     * objects instead; {@link #begin} still stores a complete single-part upload.
     */
    default boolean supportsSequentialAppend() {
        return true;
    }

    /**
     * Opens a writer for chunks produced by the server itself (for example an async ZIP package).
     * Providers with a native multipart protocol should override this; the default implementation
     * maps to {@link #begin} followed by {@link #write}.
     */
    default StorageWriter openWriter(String extension) {
        return new StorageWriter() {
            private String key;
            private long written;
            private boolean closed;

            @Override
            public void write(byte[] bytes, int offset, int length) {
                if (closed) {
                    throw new IllegalStateException("存储写入已结束");
                }
                if (length <= 0) {
                    return;
                }
                ByteArrayInputStream input = new ByteArrayInputStream(bytes, offset, length);
                if (key == null) {
                    key = StorageProvider.this.begin(input, length, extension);
                } else {
                    StorageProvider.this.write(key, written, input, length);
                }
                written += length;
            }

            @Override
            public String finish() {
                closed = true;
                return key;
            }

            @Override
            public void abort() {
                closed = true;
                String value = key;
                key = null;
                if (value != null) {
                    try {
                        StorageProvider.this.delete(value);
                    } catch (RuntimeException ignored) {
                        // Unreferenced storage objects are also reclaimed by the lifecycle cleanup.
                    }
                }
            }
        };
    }

    String put(InputStream input, long size, String extension);
    String begin(InputStream first, long size, String extension);
    void write(String key, long offset, InputStream part, long size);
    long size(String key);
    void readTo(String key, long offset, long length, OutputStream target) throws IOException;
    void delete(String key);
}
