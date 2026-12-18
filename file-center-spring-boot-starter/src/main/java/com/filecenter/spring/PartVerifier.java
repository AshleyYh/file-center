package com.filecenter.spring;

import com.filecenter.core.ApiException;
import com.filecenter.core.FileSupport;

import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;

import static com.filecenter.persistence.FileStore.number;

/** Checks both the stored part boundaries and the entire file in one streaming pass. */
final class PartVerifier extends OutputStream {
    private final List<Map<String, Object>> parts;
    private final MessageDigest file = FileSupport.digest();
    private final MessageDigest part = FileSupport.digest();
    private int index;
    private long received;

    PartVerifier(List<Map<String, Object>> parts) {
        this.parts = parts;
    }

    @Override
    public void write(int value) {
        write(new byte[]{(byte) value}, 0, 1);
    }

    @Override
    public void write(byte[] bytes, int start, int count) {
        file.update(bytes, start, count);
        while (count > 0) {
            if (index == parts.size()) {
                throw new ApiException(422, "文件超出分片总长度");
            }
            Map<String, Object> current = parts.get(index);
            long size = number(current, "size_bytes");
            int length = (int) Math.min(count, size - received);
            part.update(bytes, start, length);
            start += length;
            count -= length;
            received += length;
            if (received == size) {
                if (!FileSupport.hex(part.digest()).equals(current.get("sha256"))) {
                    throw new ApiException(422, "存储分片校验失败");
                }
                received = 0;
                index++;
            }
        }
    }

    String finish() {
        if (index != parts.size() || parts.isEmpty()) {
            throw new ApiException(422, "存储文件不完整");
        }
        return FileSupport.hex(file.digest());
    }
}
