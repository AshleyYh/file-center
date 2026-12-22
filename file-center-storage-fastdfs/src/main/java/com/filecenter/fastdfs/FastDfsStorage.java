package com.filecenter.fastdfs;

import com.filecenter.core.ApiException;
import com.filecenter.core.StorageProvider;
import com.github.tobato.fastdfs.domain.fdfs.GroupState;
import com.github.tobato.fastdfs.domain.fdfs.StorePath;
import com.github.tobato.fastdfs.domain.proto.ErrorCodeConstants;
import com.github.tobato.fastdfs.domain.proto.storage.FdfsInputStream;
import com.github.tobato.fastdfs.exception.FdfsIOException;
import com.github.tobato.fastdfs.exception.FdfsServerException;
import com.github.tobato.fastdfs.exception.FdfsUnavailableException;
import com.github.tobato.fastdfs.service.AppendFileStorageClient;
import com.github.tobato.fastdfs.service.TrackerClient;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

public final class FastDfsStorage implements StorageProvider {
    private static final int SIZE_QUERY_ATTEMPTS = 2;

    private final String id;
    private final String group;
    private final AppendFileStorageClient client;
    private final TrackerClient tracker;

    public FastDfsStorage(String id, String group, AppendFileStorageClient client, TrackerClient tracker) {
        this.id = id;
        this.group = group;
        this.client = client;
        this.tracker = tracker;
    }

    @Override public String id() { return id; }
    @Override public String type() { return "fastdfs"; }
    @Override public boolean supportsParallelUpload() { return false; }
    @Override public boolean supportsBatchedAppend() { return false; }

    @Override
    public Map<String, Object> status() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("available", false);
        for (GroupState state : tracker.listGroups()) {
            if (group.equals(state.getGroupName())) {
                result.put("available", state.getActiveCount() > 0);
                result.put("freeBytes", state.getFreeMB() * 1024L * 1024L);
                result.put("totalBytes", state.getTotalMB() * 1024L * 1024L);
                break;
            }
        }
        return result;
    }

    private String path(String key) {
        String path = key.replaceFirst("^/+", "");
        if (path.startsWith(group + "/")) {
            path = path.substring(group.length() + 1);
        }
        if (!path.matches("M[0-9A-Fa-f]{2}/[0-9A-Fa-f]{2}/[0-9A-Fa-f]{2}/[a-zA-Z0-9_.-]+") || path.contains("..")) {
            throw new ApiException(404, "文件地址无效");
        }
        return path;
    }

    private String key(StorePath stored) {
        if (stored == null || !group.equals(stored.getGroup())) {
            throw new ApiException(503, "文件存储服务异常");
        }
        return stored.getFullPath();
    }

    @Override
    public String put(InputStream input, long size, String extension) {
        return key(storageCall(() -> client.uploadFile(group, input, size, extension)));
    }

    @Override
    public String begin(InputStream input, long size, String extension) {
        return key(storageCall(() -> client.uploadAppenderFile(group, input, size, extension)));
    }

    @Override
    public void write(String key, long offset, InputStream part, long size) {
        if (offset < 0 || size <= 0 || size > Long.MAX_VALUE - offset) {
            throw new ApiException(400, "分片偏移或长度无效");
        }
        String path = path(key);
        long end = offset + size;
        long actual = fileSize(path);
        if (actual < offset || actual > end) {
            throw new ApiException(503, "存储进度异常，请稍后重试");
        }
        if (actual == end) {
            // The storage may have committed the part before the previous response was lost.
            return;
        }
        // A retry can overwrite a partial or unacknowledged chunk in place. In client 1.26.6
        // a nonzero truncate incorrectly adds the retained bytes to the request length.
        storageCall(() -> {
            client.modifyFile(group, path, part, size, offset);
            return null;
        });
        if (fileSize(path) != end) {
            throw new ApiException(503, "存储分片长度异常，请稍后重试");
        }
    }

    @Override
    public long size(String key) {
        return fileSize(path(key));
    }

    private long fileSize(String path) {
        for (int attempt = 1; ; attempt++) {
            try {
                return storageCall(() -> client.queryFileInfo(group, path)).getFileSize();
            } catch (FdfsIOException failure) {
                if (attempt >= SIZE_QUERY_ATTEMPTS) {
                    throw failure;
                }
            }
        }
    }

    // Preserve the distinction between missing content and temporary storage failures for package jobs.
    private static <T> T storageCall(Supplier<T> operation) {
        try {
            return operation.get();
        } catch (FdfsUnavailableException unavailable) {
            throw new ApiException(503, "文件存储暂时不可用");
        } catch (FdfsServerException e) {
            switch (e.getErrorCode()) {
                case ErrorCodeConstants.ERR_NO_ENOENT:
                    throw new ApiException(404, "文件不存在");
                case ErrorCodeConstants.ERR_NO_EBUSY:
                case ErrorCodeConstants.ERR_NO_EIO:
                case ErrorCodeConstants.ERR_NO_CONNREFUSED:
                    throw new ApiException(503, "文件存储暂时不可用");
                default:
                    throw e;
            }
        }
    }

    @Override
    public void readTo(String key, long offset, long length, OutputStream target) throws IOException {
        if (offset < 0 || length < 0 || length > Long.MAX_VALUE - offset) {
            throw new ApiException(416, "请求的文件范围无效");
        }
        if (length == 0) {
            return;
        }
        // FastDFS returns its socket to the pool as soon as this callback exits.
        storageCall(() -> client.downloadFile(group, path(key), offset, length, input -> {
            long remaining = length;
            byte[] buffer = new byte[64 * 1024];
            while (remaining > 0) {
                int count = input.read(buffer, 0, (int) Math.min(remaining, buffer.length));
                if (count < 0) {
                    throw new EOFException("FastDFS 文件流提前结束");
                }
                target.write(buffer, 0, count);
                remaining -= count;
            }
            if (input instanceof FdfsInputStream && !((FdfsInputStream) input).isReadCompleted()) {
                throw new IOException("FastDFS 响应长度超出请求范围");
            }
            return null;
        }));
    }

    @Override
    public void delete(String key) {
        try {
            client.deleteFile(group, path(key));
        } catch (FdfsServerException e) {
            if (e.getErrorCode() != 2) {
                throw e;
            }
        }
    }
}
