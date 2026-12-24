package com.filecenter.s3;

import com.filecenter.core.StorageFactory;
import com.filecenter.core.StorageProvider;
import org.springframework.util.unit.DataSize;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.apache.ApacheHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;

import java.net.URI;
import java.util.Map;

/** Creates S3-compatible storage providers such as MinIO and RustFS. */
public final class S3StorageFactory implements StorageFactory {
    static final int MIN_PART_SIZE = 5 * 1024 * 1024;
    static final int MAX_PART_SIZE = Integer.MAX_VALUE;

    @Override
    public String type() {
        return "s3";
    }

    @Override
    public StorageProvider create(String id, Map<String, String> options) {
        String endpoint = required(id, options, "endpoint");
        String bucket = required(id, options, "bucket");
        String accessKey = required(id, options, "access-key");
        String secretKey = required(id, options, "secret-key");
        String region = options.getOrDefault("region", "us-east-1").trim();
        if (region.isEmpty()) {
            throw new IllegalArgumentException("Invalid S3 storage configuration for " + id + ": region is empty");
        }
        URI uri;
        try {
            uri = URI.create(endpoint.trim());
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("Invalid S3 storage configuration for " + id + ": endpoint is invalid", failure);
        }
        if (uri.getHost() == null
                || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) {
            throw new IllegalArgumentException("Invalid S3 storage configuration for " + id + ": endpoint must use http or https");
        }
        if (bucket.contains("/") || bucket.trim().isEmpty()) {
            throw new IllegalArgumentException("Invalid S3 storage configuration for " + id + ": bucket is invalid");
        }
        String prefix = prefix(options.getOrDefault("prefix", ""), id);
        boolean pathStyle = !"false".equalsIgnoreCase(options.getOrDefault("path-style", "true").trim());
        int partSize = partSize(options.getOrDefault("part-size", "16MB"), id);

        S3Client client = S3Client.builder()
                .endpointOverride(uri)
                .region(Region.of(region))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(accessKey.trim(), secretKey)))
                .serviceConfiguration(S3Configuration.builder()
                        .pathStyleAccessEnabled(pathStyle)
                        .checksumValidationEnabled(false)
                        .build())
                .httpClientBuilder(ApacheHttpClient.builder())
                .build();
        return new S3Storage(id, bucket.trim(), prefix, client, partSize);
    }

    private static String required(String id, Map<String, String> options, String name) {
        String value = options.get(name);
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException("Invalid S3 storage configuration for " + id + ": missing " + name);
        }
        return value.trim();
    }

    private static String prefix(String raw, String id) {
        String value = raw == null ? "" : raw.trim();
        while (value.startsWith("/")) {
            value = value.substring(1);
        }
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        if (value.contains("..") || value.indexOf('\0') >= 0 || value.length() > 256) {
            throw new IllegalArgumentException("Invalid S3 storage configuration for " + id + ": prefix is invalid");
        }
        return value;
    }

    private static int partSize(String raw, String id) {
        long bytes;
        try {
            bytes = DataSize.parse(raw.trim()).toBytes();
        } catch (RuntimeException failure) {
            throw new IllegalArgumentException("Invalid S3 storage configuration for " + id + ": part-size is invalid", failure);
        }
        if (bytes < MIN_PART_SIZE || bytes > MAX_PART_SIZE) {
            throw new IllegalArgumentException("Invalid S3 storage configuration for " + id
                    + ": part-size must be between 5MB and 2GB");
        }
        return (int) bytes;
    }
}
