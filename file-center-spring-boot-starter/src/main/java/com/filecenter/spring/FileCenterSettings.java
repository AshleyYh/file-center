package com.filecenter.spring;

import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.core.ResolvableType;
import org.springframework.core.env.Environment;
import org.springframework.util.unit.DataSize;

import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class FileCenterSettings {
    enum Scope { OFF, USER, AUTHORIZED, PROJECT }

    private final Environment env;
    final String project;
    final String defaultProvider;
    final Map<String, Map<String, String>> providers;
    final Set<String> extensions;
    final long maxSize, chunkSize, threshold, zipThreshold;
    final int concurrency, retries, packageMaxAttempts, packageChunkSize, partsPerRequest, parallelParts;
    final boolean auth, permissions, tickets, chunked, resume, range, asyncZip, cleanup, logging;
    final Scope instant, dedup;
    final Duration uploadTtl, ticketTtl, packageTtl, unboundTtl, trashTtl, historyTtl;

    public FileCenterSettings(Environment env) {
        this.env = env;
        project = get("project-id", "default");
        defaultProvider = get("storage.default", "fastdfs-main");
        providers = Binder.get(env).bind("file-center.storage.providers",
                Bindable.<Map<String, Map<String, String>>>of(ResolvableType.forClassWithGenerics(Map.class,
                        ResolvableType.forClass(String.class), ResolvableType.forClassWithGenerics(Map.class, String.class, String.class))))
                .orElse(Collections.emptyMap());
        String allowed = get("upload.extensions", "jpg,jpeg,png,gif,apk,txt,doc,docx,xls,xlsx,pdf,avi,wmv,mp4,mov,flv,mkv,m4v,webm,mp3,wav,amr,m4a,aac,ogg,wma,flac,xml,zip");
        extensions = new LinkedHashSet<>(Arrays.asList(allowed.toLowerCase(Locale.ROOT).split(", *")));
        maxSize = bytes("upload.max-file-size", "10GB");
        chunkSize = bytes("upload.chunk-size", "5MB");
        threshold = bytes("upload.chunk-threshold", "5MB");
        concurrency = Integer.parseInt(get("upload.max-concurrent-files", "3"));
        retries = Integer.parseInt(get("upload.max-retries", "3"));
        partsPerRequest = Integer.parseInt(get("upload.parts-per-request", "1"));
        parallelParts = Integer.parseInt(get("upload.max-concurrent-parts", "3"));
        auth = enabled("auth.enabled");
        permissions = auth && enabled("auth.permission-enabled");
        tickets = enabled("auth.signed-url-enabled");
        chunked = enabled("upload.chunk-enabled");
        resume = enabled("upload.resume-enabled");
        range = enabled("download.range-enabled");
        asyncZip = enabled("download.async-zip-enabled");
        zipThreshold = bytes("download.async-zip-threshold", "500MB");
        packageMaxAttempts = Integer.parseInt(get("download.package-max-attempts", "3"));
        long packageChunk = bytes("download.package-chunk-size", "16MB");
        packageChunkSize = packageChunk > 0 && packageChunk <= Integer.MAX_VALUE ? (int) packageChunk : 0;
        cleanup = enabled("cleanup.enabled");
        logging = enabled("admin.operation-log-enabled");
        instant = auth && enabled("instant-upload.enabled") ? scope("instant-upload.scope", "USER") : Scope.OFF;
        dedup = enabled("deduplication.enabled") ? scope("deduplication.scope", "PROJECT") : Scope.OFF;
        uploadTtl = ttl("upload.task-expire", "7d");
        ticketTtl = ttl("auth.signed-url-expire", "10m");
        packageTtl = ttl("download.package-expire", "24h");
        unboundTtl = ttl("cleanup.unbound-file-expire", "24h");
        trashTtl = ttl("cleanup.recycle-bin-expire", "30d");
        historyTtl = ttl("cleanup.history-expire", "90d");
        if (!project.matches("[a-zA-Z0-9_-]{1,48}") || maxSize < 1 || chunkSize < 1 || threshold < 1
                || maxSize / chunkSize >= Integer.MAX_VALUE || concurrency < 1 || retries < 0 || zipThreshold < 1 || packageMaxAttempts < 1
                || packageChunkSize < 1
                || partsPerRequest < 1 || partsPerRequest > 50 || parallelParts < 1 || parallelParts > 50
                || dedup == Scope.AUTHORIZED || !"SHA256".equalsIgnoreCase(get("deduplication.algorithm", "SHA256"))) {
            throw new IllegalArgumentException("Invalid file-center configuration");
        }
    }

    private String get(String name, String fallback) {
        return env.getProperty("file-center." + name, fallback);
    }

    private Scope scope(String name, String fallback) {
        return Scope.valueOf(get(name, fallback).toUpperCase(Locale.ROOT));
    }

    private long bytes(String name, String fallback) {
        return DataSize.parse(get(name, fallback)).toBytes();
    }

    private Duration ttl(String name, String fallback) {
        Duration duration = DurationStyle.detectAndParse(get(name, fallback));
        if (duration.getSeconds() < 1) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return duration;
    }

    private boolean enabled(String name) {
        return env.getProperty("file-center." + name, Boolean.class, true);
    }

    String providerFor(String scene) {
        return get("scenes." + scene + ".provider", defaultProvider);
    }
}
