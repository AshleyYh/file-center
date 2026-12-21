package com.filecenter.core;

/** Internal descriptor, never serialized by the HTTP API. */
public final class StoredFile {
    public final String provider;
    public final String key;
    public final String name;
    /** Known source length in bytes, or -1 for a legacy reference without metadata. */
    public final long size;

    public StoredFile(String provider, String key, String name) {
        this(provider, key, name, -1);
    }

    public StoredFile(String provider, String key, String name, long size) {
        this.provider = provider;
        this.key = key;
        this.name = name;
        this.size = size;
    }
}
