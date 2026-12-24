package com.filecenter.s3;

import com.filecenter.core.ApiException;
import com.filecenter.core.FileSupport;
import com.filecenter.core.StorageProvider;
import com.filecenter.core.StorageWriter;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompletedMultipartUpload;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/** S3-compatible object storage adapter (MinIO, RustFS and other S3 protocol services). */
public final class S3Storage implements StorageProvider {
    private static final int MAX_PART_NUMBER = 10000;
    private static final String OUTPUT_CONTENT_TYPE = "application/octet-stream";

    private final String id;
    private final String bucket;
    private final String prefix;
    private final S3Client client;
    private final int partSize;

    S3Storage(String id, String bucket, String prefix, S3Client client, int partSize) {
        this.id = id;
        this.bucket = bucket;
        this.prefix = prefix;
        this.client = client;
        this.partSize = partSize;
    }

    @Override public String id() { return id; }
    @Override public String type() { return "s3"; }
    @Override public boolean supportsParallelUpload() { return true; }
    @Override public boolean supportsBatchedAppend() { return false; }
    @Override public boolean supportsSequentialAppend() { return false; }

    @Override
    public Map<String, Object> status() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("available", false);
        result.put("bucket", bucket);
        try {
            client.headBucket(HeadBucketRequest.builder().bucket(bucket).build());
            result.put("available", true);
        } catch (RuntimeException ignored) {
            // Report misconfigured or unreachable storage without failing the admin overview.
        }
        return result;
    }

    private String nextKey(String extension) {
        String ext = extension == null ? "" : extension.replaceAll("[^A-Za-z0-9]", "").toLowerCase(Locale.ROOT);
        if (ext.length() > 16) {
            ext = ext.substring(0, 16);
        }
        String name = FileSupport.id() + (ext.isEmpty() ? "" : "." + ext);
        return prefix.isEmpty() ? name : prefix + "/" + name;
    }

    private String checkedKey(String key) {
        if (key == null || key.isEmpty() || key.length() > 1024 || key.startsWith("/") || key.endsWith("/")
                || key.contains("..") || key.indexOf('\0') >= 0) {
            throw new ApiException(404, "文件地址无效");
        }
        return key;
    }

    @Override
    public String put(InputStream input, long size, String extension) {
        if (input == null || size < 0) {
            throw new ApiException(400, "文件内容无效");
        }
        String key = nextKey(extension);
        RequestBody body = size == 0 ? RequestBody.empty() : RequestBody.fromInputStream(input, size);
        PutObjectRequest request = PutObjectRequest.builder()
                .bucket(bucket)
                .key(key)
                .contentType(OUTPUT_CONTENT_TYPE)
                .build();
        storageCall(() -> {
            client.putObject(request, body);
            return null;
        });
        return key;
    }

    /** S3 has no append protocol; a single-part upload is stored as a regular complete object. */
    @Override
    public String begin(InputStream input, long size, String extension) {
        return put(input, size, extension);
    }

    @Override
    public void write(String key, long offset, InputStream part, long size) {
        checkedKey(key);
        throw new ApiException(409, "该文件存储不支持顺序追加上传");
    }

    @Override
    public long size(String key) {
        String object = checkedKey(key);
        HeadObjectResponse head = storageCall(() -> client.headObject(
                HeadObjectRequest.builder().bucket(bucket).key(object).build()));
        Long length = head.contentLength();
        if (length == null) {
            throw new ApiException(503, "文件存储暂时不可用");
        }
        return length;
    }

    @Override
    public void readTo(String key, long offset, long length, OutputStream target) throws IOException {
        String object = checkedKey(key);
        if (offset < 0 || length < 0 || length > Long.MAX_VALUE - offset) {
            throw new ApiException(416, "请求的文件范围无效");
        }
        if (length == 0) {
            return;
        }
        GetObjectRequest request = GetObjectRequest.builder()
                .bucket(bucket)
                .key(object)
                .range("bytes=" + offset + "-" + (offset + length - 1))
                .build();
        ResponseInputStream<GetObjectResponse> input = storageCall(() -> client.getObject(request));
        try {
            long remaining = length;
            byte[] buffer = new byte[64 * 1024];
            while (remaining > 0) {
                int count = input.read(buffer, 0, (int) Math.min(remaining, buffer.length));
                if (count < 0) {
                    throw new EOFException("S3 文件流提前结束");
                }
                target.write(buffer, 0, count);
                remaining -= count;
            }
        } finally {
            input.close();
        }
    }

    @Override
    public void delete(String key) {
        String object = checkedKey(key);
        storageCall(() -> {
            client.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(object).build());
            return null;
        });
    }

    @Override
    public StorageWriter openWriter(String extension) {
        return new MultipartWriter(nextKey(extension));
    }

    private static <T> T storageCall(Supplier<T> operation) {
        try {
            return operation.get();
        } catch (NoSuchKeyException missing) {
            throw new ApiException(404, "文件不存在");
        } catch (NoSuchBucketException missing) {
            throw new ApiException(503, "文件存储暂时不可用");
        } catch (S3Exception failure) {
            int status = failure.statusCode();
            if (status == 404) {
                throw new ApiException(404, "文件不存在");
            }
            if (status == 416) {
                throw new ApiException(416, "请求的文件范围无效");
            }
            throw new ApiException(503, "文件存储暂时不可用");
        } catch (SdkClientException failure) {
            throw new ApiException(503, "文件存储暂时不可用");
        }
    }

    /**
     * Buffers chunks into S3 multipart parts and completes them atomically on finish(). Only one
     * part of the configured size is held in memory; an aborted writer never publishes an object.
     */
    private final class MultipartWriter implements StorageWriter {
        private final String objectKey;
        private final byte[] buffer;
        private int buffered;
        private String uploadId;
        private int partNumber;
        private final List<CompletedPart> parts = new ArrayList<>();
        private boolean finished;
        private boolean aborted;

        private MultipartWriter(String objectKey) {
            this.objectKey = objectKey;
            this.buffer = new byte[partSize];
        }

        @Override
        public void write(byte[] bytes, int offset, int length) {
            if (aborted || finished) {
                throw new IllegalStateException("存储写入已结束");
            }
            if (bytes == null) {
                throw new NullPointerException();
            }
            if (offset < 0 || length < 0 || offset > bytes.length - length) {
                throw new IndexOutOfBoundsException();
            }
            while (length > 0) {
                if (buffered == buffer.length) {
                    flushBuffer();
                }
                int count = Math.min(length, buffer.length - buffered);
                System.arraycopy(bytes, offset, buffer, buffered, count);
                buffered += count;
                offset += count;
                length -= count;
            }
            if (buffered == buffer.length) {
                flushBuffer();
            }
        }

        private void flushBuffer() {
            if (buffered == 0) {
                return;
            }
            if (partNumber >= MAX_PART_NUMBER) {
                throw new ApiException(503, "附件包超过存储分片上限");
            }
            if (uploadId == null) {
                CreateMultipartUploadRequest create = CreateMultipartUploadRequest.builder()
                        .bucket(bucket)
                        .key(objectKey)
                        .contentType(OUTPUT_CONTENT_TYPE)
                        .build();
                CreateMultipartUploadResponse response = storageCall(() -> client.createMultipartUpload(create));
                uploadId = response.uploadId();
                if (uploadId == null || uploadId.isEmpty()) {
                    throw new ApiException(503, "文件存储暂时不可用");
                }
            }
            final String currentUpload = uploadId;
            final int number = ++partNumber;
            final byte[] chunk = Arrays.copyOf(buffer, buffered);
            UploadPartRequest request = UploadPartRequest.builder()
                    .bucket(bucket)
                    .key(objectKey)
                    .uploadId(currentUpload)
                    .partNumber(number)
                    .contentLength((long) chunk.length)
                    .build();
            UploadPartResponse response = storageCall(() -> client.uploadPart(request, RequestBody.fromBytes(chunk)));
            parts.add(CompletedPart.builder().partNumber(number).eTag(response.eTag()).build());
            buffered = 0;
        }

        @Override
        public String finish() {
            if (finished) {
                return objectKey;
            }
            if (aborted) {
                throw new IllegalStateException("存储写入已结束");
            }
            if (uploadId == null && buffered == 0) {
                finished = true;
                return null;
            }
            try {
                if (uploadId == null) {
                    RequestBody body = RequestBody.fromBytes(Arrays.copyOf(buffer, buffered));
                    PutObjectRequest request = PutObjectRequest.builder()
                            .bucket(bucket)
                            .key(objectKey)
                            .contentType(OUTPUT_CONTENT_TYPE)
                            .build();
                    storageCall(() -> {
                        client.putObject(request, body);
                        return null;
                    });
                } else {
                    flushBuffer();
                    final String currentUpload = uploadId;
                    final CompletedMultipartUpload multipart = CompletedMultipartUpload.builder()
                            .parts(new ArrayList<>(parts))
                            .build();
                    CompleteMultipartUploadRequest request = CompleteMultipartUploadRequest.builder()
                            .bucket(bucket)
                            .key(objectKey)
                            .uploadId(currentUpload)
                            .multipartUpload(multipart)
                            .build();
                    storageCall(() -> {
                        client.completeMultipartUpload(request);
                        return null;
                    });
                }
                finished = true;
                return objectKey;
            } catch (RuntimeException failure) {
                release();
                throw failure;
            }
        }

        @Override
        public void abort() {
            if (aborted) {
                return;
            }
            aborted = true;
            release();
        }

        private void release() {
            String currentUpload = uploadId;
            uploadId = null;
            parts.clear();
            buffered = 0;
            if (currentUpload != null && !finished) {
                try {
                    AbortMultipartUploadRequest request = AbortMultipartUploadRequest.builder()
                            .bucket(bucket)
                            .key(objectKey)
                            .uploadId(currentUpload)
                            .build();
                    client.abortMultipartUpload(request);
                    return;
                } catch (RuntimeException ignored) {
                    // A complete request whose response was lost leaves an object to remove below.
                }
            }
            if (finished || currentUpload != null) {
                try {
                    client.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(objectKey).build());
                } catch (RuntimeException ignored) {
                    // Unreferenced storage objects are also reclaimed by the lifecycle cleanup.
                }
            }
        }
    }
}
