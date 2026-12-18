package com.filecenter.core;

import java.util.Map;

/** The host can install several independent storage implementations and route by provider ID. */
public interface StorageFactory {
    String type();
    StorageProvider create(String id, Map<String, String> options);
}
