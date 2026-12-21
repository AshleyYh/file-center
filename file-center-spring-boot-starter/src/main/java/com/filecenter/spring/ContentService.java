package com.filecenter.spring;

import com.filecenter.core.ApiException;
import com.filecenter.core.ByteRange;
import com.filecenter.core.FilePermissionProvider.Action;
import com.filecenter.core.StorageProvider;
import com.filecenter.core.StoredFile;
import com.filecenter.persistence.FileStore;
import com.filecenter.persistence.TicketStore;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import static com.filecenter.core.FileSupport.*;
import static com.filecenter.persistence.FileStore.text;

final class ContentService {
    private final FileAccess access;
    private final FileStore db;
    private final TicketStore tickets;
    private final String prefix;

    ContentService(FileAccess access, TicketStore tickets) {
        this.access = access;
        this.db = access.db;
        this.tickets = tickets;
        this.prefix = "file-center:" + db.project + ":content:";
    }

    static Action purpose(String value) {
        if ("preview".equals(value)) {
            return Action.PREVIEW;
        }
        if ("download".equals(value)) {
            return Action.DOWNLOAD;
        }
        throw new ApiException(400, "无效的访问用途");
    }

    Map<String, Object> ticket(String scene, String business, String problem, String reference, String purpose) {
        String owner = access.user();
        Action action = purpose(purpose);
        StoredFile file = access.resolve(owner, scene, business, problem, reference, action);
        String fileId = reference.startsWith("fc:") ? fileId(reference) : "";
        return issue(owner, fileId, file, action, "");
    }

    Map<String, Object> adminTicket(String id, String purpose) {
        String admin = access.admin(true);
        return issue(admin, id, access.stored(db.row("fc_file", id, false)), purpose(purpose), "");
    }

    Map<String, Object> issue(String actor, String fileId, StoredFile file, Action action, String packageId) {
        if (!access.settings.tickets || tickets == null) {
            throw new ApiException(403, "文件临时授权未开启");
        }
        String token = id() + id();
        StringBuilder encoded = new StringBuilder();
        for (String field : new String[] {action.name(), file.provider, file.key, file.name, fileId, packageId}) {
            encoded.append(Base64.getUrlEncoder().withoutPadding().encodeToString(field.getBytes(StandardCharsets.UTF_8))).append('.');
        }
        db.log(actor, action.name(), fileId.isEmpty() ? packageId : fileId, safeName(file.name));
        tickets.put(prefix + sha256(token), encoded.toString(), access.settings.ticketTtl);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("path", "/content/" + token);
        result.put("expiresIn", access.settings.ticketTtl.getSeconds());
        return result;
    }

    void redeem(String token, PackageService packages, HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (!access.settings.tickets || tickets == null || !token.matches("[a-f0-9]{64}")) {
            throw new ApiException(403, "文件访问凭证无效");
        }
        String value = tickets.get(prefix + sha256(token));
        if (value == null) {
            throw new ApiException(410, "文件访问凭证已过期");
        }
        String[] values = value.split("[.]", -1);
        for (int i = 0; i < values.length; i++) {
            values[i] = new String(Base64.getUrlDecoder().decode(values[i]), StandardCharsets.UTF_8);
        }
        if (!values[4].isEmpty() && "TRASH".equals(db.row("fc_file", values[4], false).get("status"))) {
            throw new ApiException(410, "文件已删除");
        }
        if (!values[5].isEmpty()) {
            packages.download(values[5], true, request, response);
            return;
        }
        send(new StoredFile(values[1], values[2], values[3]), Action.valueOf(values[0]), request, response);
    }

    Map<String, Object> authorizedFile(String id, Action action) {
        String owner = access.user();
        Map<String, Object> file = db.row("fc_file", id, false);
        access.check(owner, action, text(file, "scene"), text(file, "business_id"), text(file, "problem_id"));
        if ("UNBOUND".equals(file.get("status"))) {
            access.requireOwner(file, owner);
        }
        if ("TRASH".equals(file.get("status"))) {
            throw new ApiException(410, "文件已删除");
        }
        return file;
    }

    void direct(String id, Action action, HttpServletRequest request, HttpServletResponse response) throws IOException {
        StoredFile file = access.stored(authorizedFile(id, action));
        db.log(access.user(), action.name(), id, safeName(file.name));
        send(file, action, request, response);
    }

    void send(StoredFile file, Action action, HttpServletRequest request, HttpServletResponse response) throws IOException {
        StorageProvider provider = access.storage.get(file.provider);
        long length = provider.size(file.key);
        if (length <= 0) {
            throw new ApiException(404, "文件内容为空");
        }
        if (file.size >= 0 && file.size != length) {
            throw new ApiException(409, "附件长度已变化，请重新下载");
        }
        String etag = "\"" + sha256(file.provider + ":" + file.key + ":" + length) + "\"";
        String ifRange = request.getHeader("If-Range");
        boolean range = access.settings.range && (ifRange == null || etag.equals(ifRange));
        ByteRange part;
        try {
            part = ByteRange.parse(range ? request.getHeader("Range") : null, length);
        } catch (ApiException e) {
            response.setStatus(416);
            response.setHeader("Content-Range", "bytes */" + length);
            response.setContentLengthLong(0);
            return;
        }
        String name = safeName(file.name);
        String mime = mediaType(extension(name));
        boolean inline = action == Action.PREVIEW && mime != null;
        response.setStatus(part.partial ? 206 : 200);
        response.setContentType(inline ? mime : "application/octet-stream");
        setDisposition(response, name, inline);
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("ETag", etag);
        response.setHeader("Accept-Ranges", access.settings.range ? "bytes" : "none");
        if (part.partial) {
            response.setHeader("Content-Range", "bytes " + part.start + "-" + part.end + "/" + length);
        }
        response.setContentLengthLong(part.length());
        if (!"HEAD".equals(request.getMethod())) {
            OutputStream out = response.getOutputStream();
            provider.readTo(file.key, part.start, part.length(), out);
            out.flush();
        }
    }

    static void setDisposition(HttpServletResponse response, String name, boolean inline) throws IOException {
        response.setHeader("Content-Disposition", (inline ? "inline" : "attachment") + "; filename*=UTF-8''" +
                URLEncoder.encode(name, "UTF-8").replace("+", "%20"));
    }

    private static String mediaType(String extension) {
        switch (extension) {
            case "jpg": case "jpeg": return "image/jpeg";
            case "png": case "gif": case "bmp": case "webp": return "image/" + extension;
            case "m4v": case "mp4": return "video/mp4";
            case "mov": return "video/quicktime";
            case "avi": return "video/x-msvideo";
            case "wmv": return "video/x-ms-wmv";
            case "flv": return "video/x-flv";
            case "mkv": return "video/x-matroska";
            case "webm": return "video/webm";
            case "mp3": return "audio/mpeg";
            case "m4a": return "audio/mp4";
            case "wma": return "audio/x-ms-wma";
            case "wav": case "aac": case "amr": case "ogg": case "flac": return "audio/" + extension;
            case "pdf": return "application/pdf";
            case "txt": return "text/plain;charset=UTF-8";
            default: return null;
        }
    }
}
