package com.filecenter.spring;

import com.filecenter.core.ApiException;
import com.filecenter.core.FileSupport;

import java.util.Locale;

public class UploadRequest {
    public String requestId;
    public String scene;
    public String businessId;
    public String problemId;
    public String fileName;
    public long size;
    public String sha256;

    static String required(String value, int limit) {
        if (value == null || value.trim().isEmpty() || value.length() > limit || value.indexOf(0) >= 0) {
            throw new ApiException(400, "缺少有效的业务或任务参数");
        }
        return value;
    }

    void validate(FileCenterSettings config) {
        required(requestId, 160);
        required(scene, 48);
        required(businessId, 96);
        problemId = problemId == null ? "" : problemId;
        if (problemId.length() > 96 || !scene.matches("[A-Za-z0-9_-]+")) {
            throw new ApiException(400, "附件业务标识无效");
        }
        required(fileName, 255);
        if (!fileName.equals(FileSupport.safeName(fileName)) || !config.extensions.contains(FileSupport.extension(fileName))) {
            throw new ApiException(400, "文件名或文件格式不支持");
        }
        if (size <= 0 || size > config.maxSize || !config.chunked && size > config.threshold) {
            throw new ApiException(413, "文件为空或超出大小限制");
        }
        sha256 = sha256 == null ? "" : sha256.toLowerCase(Locale.ROOT);
        if (!sha256.isEmpty() && !sha256.matches("[0-9a-f]{64}")) {
            throw new ApiException(400, "文件摘要格式错误");
        }
    }
}
