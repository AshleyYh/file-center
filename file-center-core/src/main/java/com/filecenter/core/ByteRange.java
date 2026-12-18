package com.filecenter.core;

/** A single inclusive HTTP byte range. Offset and length are passed to the storage SDK. */
public final class ByteRange {
    public final long start;
    public final long end;
    public final boolean partial;

    private ByteRange(long start, long end, boolean partial) {
        this.start = start;
        this.end = end;
        this.partial = partial;
    }

    public long length() {
        return end - start + 1;
    }

    public static ByteRange parse(String value, long size) {
        if (value == null || !value.startsWith("bytes=")) {
            return new ByteRange(0, size - 1, false);
        }
        String range = value.substring(6).trim();
        if (!range.matches("[0-9]*-[0-9]*") || size <= 0) {
            throw invalid();
        }
        int dash = range.indexOf('-');
        try {
            if (dash == 0) {
                long suffix = Long.parseLong(range.substring(1));
                if (suffix == 0) {
                    throw invalid();
                }
                return new ByteRange(Math.max(0L, size - suffix), size - 1, true);
            }
            long start = Long.parseLong(range.substring(0, dash));
            long end = dash == range.length() - 1 ? size - 1 : Long.parseLong(range.substring(dash + 1));
            if (start >= size || end < start) {
                throw invalid();
            }
            return new ByteRange(start, Math.min(end, size - 1), true);
        } catch (NumberFormatException e) {
            throw invalid();
        }
    }

    private static ApiException invalid() {
        return new ApiException(416, "请求的文件范围无效");
    }
}
