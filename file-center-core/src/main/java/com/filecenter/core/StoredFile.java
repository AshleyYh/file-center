package com.filecenter.core;

/** Internal descriptor, never serialized by the HTTP API. */
public final class StoredFile {
    public final String provider;
    public final String key;
    public final String name;

    public StoredFile(String provider, String key, String name) {
        this.provider = provider;
        this.key = key;
        this.name = name;
    }
}
