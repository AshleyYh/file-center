package com.filecenter.spring;

import com.filecenter.core.ApiException;
import com.filecenter.core.StorageFactory;
import com.filecenter.core.StorageProvider;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class StorageRegistry {
    private final Map<String, StorageProvider> providers = new LinkedHashMap<>();

    StorageRegistry(FileCenterSettings settings, List<StorageFactory> factories, List<StorageProvider> custom) {
        custom.forEach(this::add);
        Map<String, Map<String, String>> configured = settings.providers;
        if (configured.isEmpty() && providers.isEmpty()) {
            configured = Collections.singletonMap(settings.defaultProvider, Collections.singletonMap("type", "fastdfs"));
        }
        configured.forEach((id, options) -> {
            if (!Boolean.parseBoolean(options.getOrDefault("enabled", "true"))) {
                return;
            }
            StorageFactory factory = factories.stream().filter(f -> f.type().equals(options.get("type")))
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("Missing storage adapter: " + id));
            add(factory.create(id, options));
        });
        if (!providers.containsKey(settings.defaultProvider)) {
            throw new IllegalArgumentException("Missing default file-center storage provider");
        }
    }

    private void add(StorageProvider provider) {
        if (!provider.id().matches("[A-Za-z0-9_-]{1,64}") || providers.putIfAbsent(provider.id(), provider) != null) {
            throw new IllegalArgumentException("Invalid or duplicate storage id: " + provider.id());
        }
    }

    StorageProvider get(String id) {
        StorageProvider provider = providers.get(id);
        if (provider == null) {
            throw new ApiException(503, "文件存储暂时不可用");
        }
        return provider;
    }
}
