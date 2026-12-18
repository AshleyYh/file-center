package com.filecenter.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.UUID;

public final class FileSupport {
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private FileSupport() { }

    public static String id() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    public static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String sha256(String value) {
        return hex(digest().digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    public static String hex(byte[] bytes) {
        char[] result = new char[bytes.length * 2];
        int index = 0;
        for (byte value : bytes) {
            result[index++] = HEX[(value & 255) >>> 4];
            result[index++] = HEX[value & 15];
        }
        return new String(result);
    }

    public static String extension(String name) {
        int index = name.lastIndexOf('.');
        return index > 0 ? name.substring(index + 1).toLowerCase(Locale.ROOT) : "";
    }

    public static String safeName(String name) {
        if (name == null || name.trim().isEmpty()) {
            return "attachment";
        }
        return name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
    }

    public static String fileId(String reference) {
        if (reference == null || !reference.matches("fc:[0-9a-f]{32}")) {
            throw new ApiException(400, "附件标识无效");
        }
        return reference.substring(3);
    }
}
