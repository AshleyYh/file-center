package com.filecenter.s3;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/** Minimal in-process S3 HTTP stub used to exercise the real AWS SDK client and adapter. */
final class S3StubServer {
    static final String BUCKET = "test-bucket";

    final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    final Map<String, Multipart> uploads = new ConcurrentHashMap<>();
    final List<String> requests = new CopyOnWriteArrayList<>();
    final List<Integer> uploadedPartSizes = new CopyOnWriteArrayList<>();
    final AtomicInteger completeCalls = new AtomicInteger();
    final AtomicInteger abortCalls = new AtomicInteger();
    volatile int failStatus;
    volatile boolean bucketAvailable = true;
    private final HttpServer server;
    private final AtomicInteger uploadSequence = new AtomicInteger();

    S3StubServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    String endpoint() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    void stop() {
        server.stop(0);
    }

    Map<String, String> options() {
        Map<String, String> options = new LinkedHashMap<>();
        options.put("endpoint", endpoint());
        options.put("bucket", BUCKET);
        options.put("access-key", "minioadmin");
        options.put("secret-key", "minioadmin");
        options.put("region", "us-east-1");
        return options;
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            String method = exchange.getRequestMethod();
            String path = URLDecoder.decode(exchange.getRequestURI().getPath(), "UTF-8");
            Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
            byte[] body = read(exchange.getRequestBody());
            if (isAwsChunked(exchange)) {
                body = decodeAwsChunked(body);
            }
            requests.add(method + " " + path + (query.isEmpty() ? "" : " " + query.keySet()));
            int failure = failStatus;
            if (failure != 0) {
                exchange.getResponseHeaders().set("Content-Type", "application/xml");
                send(exchange, failure, error("InternalError", path));
                return;
            }
            if (path.equals("/" + BUCKET)) {
                if (method.equals("HEAD")) {
                    if (bucketAvailable) {
                        exchange.getResponseHeaders().set("Content-Length", "0");
                        exchange.sendResponseHeaders(200, -1);
                    } else {
                        errorResponse(exchange, 404, "NoSuchBucket", path);
                    }
                    return;
                }
            }
            if (!path.startsWith("/" + BUCKET + "/")) {
                errorResponse(exchange, 404, "NoSuchKey", path);
                return;
            }
            String key = path.substring(BUCKET.length() + 2);
            boolean uploadsFlag = query.containsKey("uploads");
            String uploadId = query.get("uploadId");
            String partNumber = query.get("partNumber");
            if (method.equals("POST") && uploadsFlag) {
                String id = "upload-" + uploadSequence.incrementAndGet();
                uploads.put(id, new Multipart(key));
                String xml = "<InitiateMultipartUploadResult xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">"
                        + "<Bucket>" + BUCKET + "</Bucket><Key>" + key + "</Key><UploadId>" + id + "</UploadId>"
                        + "</InitiateMultipartUploadResult>";
                xml(exchange, 200, xml);
                return;
            }
            if (method.equals("PUT") && uploadId != null) {
                Multipart upload = uploads.get(uploadId);
                if (upload == null) {
                    errorResponse(exchange, 404, "NoSuchUpload", path);
                    return;
                }
                int number = Integer.parseInt(partNumber);
                upload.parts.put(number, body);
                uploadedPartSizes.add(body.length);
                exchange.getResponseHeaders().set("ETag", "\"" + md5(body) + "\"");
                exchange.sendResponseHeaders(200, -1);
                return;
            }
            if (method.equals("PUT")) {
                objects.put(key, body);
                exchange.getResponseHeaders().set("ETag", "\"" + md5(body) + "\"");
                exchange.sendResponseHeaders(200, -1);
                return;
            }
            if (method.equals("HEAD")) {
                byte[] data = objects.get(key);
                if (data == null) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                exchange.getResponseHeaders().set("Content-Length", String.valueOf(data.length));
                exchange.getResponseHeaders().set("ETag", "\"" + md5(data) + "\"");
                exchange.sendResponseHeaders(200, -1);
                return;
            }
            if (method.equals("GET")) {
                byte[] data = objects.get(key);
                if (data == null) {
                    errorResponse(exchange, 404, "NoSuchKey", path);
                    return;
                }
                String range = exchange.getRequestHeaders().getFirst("Range");
                if (range == null) {
                    exchange.getResponseHeaders().set("Content-Length", String.valueOf(data.length));
                    exchange.sendResponseHeaders(200, data.length);
                    exchange.getResponseBody().write(data);
                    return;
                }
                String[] bounds = range.replace("bytes=", "").split("-");
                int start = Integer.parseInt(bounds[0]);
                int end = Integer.parseInt(bounds[1]);
                if (start < 0 || start >= data.length || end < start || end >= data.length) {
                    errorResponse(exchange, 416, "InvalidRange", path);
                    return;
                }
                int length = end - start + 1;
                exchange.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + end + "/" + data.length);
                exchange.getResponseHeaders().set("Content-Length", String.valueOf(length));
                exchange.sendResponseHeaders(206, length);
                exchange.getResponseBody().write(data, start, length);
                return;
            }
            if (method.equals("POST") && uploadId != null) {
                Multipart upload = uploads.remove(uploadId);
                if (upload == null) {
                    errorResponse(exchange, 404, "NoSuchUpload", path);
                    return;
                }
                completeCalls.incrementAndGet();
                ByteArrayOutputStream combined = new ByteArrayOutputStream();
                List<Integer> numbers = new ArrayList<>(upload.parts.keySet());
                Collections.sort(numbers);
                for (Integer number : numbers) {
                    combined.write(upload.parts.get(number));
                }
                objects.put(upload.key, combined.toByteArray());
                String xml = "<CompleteMultipartUploadResult xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">"
                        + "<Location>" + endpoint() + "/" + BUCKET + "/" + upload.key + "</Location>"
                        + "<Bucket>" + BUCKET + "</Bucket><Key>" + upload.key + "</Key><ETag>\"complete-etag\"</ETag>"
                        + "</CompleteMultipartUploadResult>";
                xml(exchange, 200, xml);
                return;
            }
            if (method.equals("DELETE") && uploadId != null) {
                abortCalls.incrementAndGet();
                if (uploads.remove(uploadId) == null) {
                    errorResponse(exchange, 404, "NoSuchUpload", path);
                    return;
                }
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            if (method.equals("DELETE")) {
                objects.remove(key);
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            errorResponse(exchange, 400, "BadRequest", path);
        } catch (RuntimeException failure) {
            errorResponse(exchange, 500, "InternalError", "/");
        } finally {
            exchange.close();
        }
    }

    private void errorResponse(HttpExchange exchange, int status, String code, String path) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/xml");
        send(exchange, status, error(code, path));
    }

    private void xml(HttpExchange exchange, int status, String xml) throws IOException {
        byte[] bytes = xml.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/xml");
        exchange.getResponseHeaders().set("Content-Length", String.valueOf(bytes.length));
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private void send(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Length", String.valueOf(body.length));
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }

    private static boolean isAwsChunked(HttpExchange exchange) {
        String encoding = exchange.getRequestHeaders().getFirst("Content-Encoding");
        if (encoding != null && encoding.toLowerCase().contains("aws-chunked")) {
            return true;
        }
        String sha = exchange.getRequestHeaders().getFirst("X-Amz-Content-Sha256");
        return sha != null && sha.startsWith("STREAMING");
    }

    private static byte[] decodeAwsChunked(byte[] raw) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        int position = 0;
        while (position < raw.length) {
            int lineEnd = -1;
            for (int index = position; index + 1 < raw.length; index++) {
                if (raw[index] == '\r' && raw[index + 1] == '\n') {
                    lineEnd = index;
                    break;
                }
            }
            if (lineEnd < 0) {
                output.write(raw, position, raw.length - position);
                break;
            }
            String line = new String(raw, position, lineEnd - position, StandardCharsets.ISO_8859_1);
            int marker = line.indexOf(';');
            String sizeText = (marker >= 0 ? line.substring(0, marker) : line).trim();
            int size;
            try {
                size = Integer.parseInt(sizeText, 16);
            } catch (NumberFormatException failure) {
                output.write(raw, position, raw.length - position);
                break;
            }
            position = lineEnd + 2;
            if (size == 0) {
                break;
            }
            int copy = Math.min(size, raw.length - position);
            output.write(raw, position, copy);
            position += copy;
            if (position + 1 < raw.length && raw[position] == '\r' && raw[position + 1] == '\n') {
                position += 2;
            }
        }
        return output.toByteArray();
    }

    private static String md5(byte[] data) {
        try {
            byte[] digest = MessageDigest.getInstance("MD5").digest(data);
            StringBuilder value = new StringBuilder();
            for (byte item : digest) {
                value.append(String.format("%02x", item & 255));
            }
            return value.toString();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static byte[] error(String code, String path) {
        return ("<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error><Code>" + code + "</Code><Message>" + code
                + "</Message><Resource>" + path + "</Resource><RequestId>request-1</RequestId></Error>")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] read(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = input.read(buffer)) != -1) {
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> result = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) {
            return result;
        }
        for (String pair : raw.split("&")) {
            int index = pair.indexOf('=');
            if (index < 0) {
                result.put(pair, "");
            } else {
                result.put(pair.substring(0, index), pair.substring(index + 1));
            }
        }
        return result;
    }

    private static final class Multipart {
        final String key;
        final Map<Integer, byte[]> parts = new ConcurrentHashMap<>();

        Multipart(String key) {
            this.key = key;
        }
    }
}
