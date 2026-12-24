package com.filecenter.core;

import java.io.IOException;

/**
 * Sequential writer for storage-side generated content, such as a packaged ZIP archive.
 * Data may be written in chunks; the object becomes visible only after {@link #finish()}.
 */
public interface StorageWriter {
    void write(byte[] bytes, int offset, int length) throws IOException;

    /** Commits the content and returns its storage key, or {@code null} if nothing was written. */
    String finish() throws IOException;

    /** Releases incomplete or failed content. Callers may invoke this more than once. */
    void abort();
}
