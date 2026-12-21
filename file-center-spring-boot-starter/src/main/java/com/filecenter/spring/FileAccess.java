package com.filecenter.spring;

import com.filecenter.core.ApiException;
import com.filecenter.core.FileIdentityProvider;
import com.filecenter.core.FilePermissionProvider;
import com.filecenter.core.FilePermissionProvider.Action;
import com.filecenter.core.FileSupport;
import com.filecenter.core.StoredFile;
import com.filecenter.persistence.FileStore;

import java.util.Map;
import static com.filecenter.persistence.FileStore.text;

final class FileAccess {
    final FileCenterSettings settings;
    final FileStore db;
    final StorageRegistry storage;
    final FilePermissionProvider policy;
    private final FileIdentityProvider identity;

    FileAccess(FileCenterSettings settings, FileStore db, StorageRegistry storage,
               FileIdentityProvider identity, FilePermissionProvider policy) {
        this.settings = settings;
        this.db = db;
        this.storage = storage;
        this.policy = policy;
        this.identity = identity;
        if (settings.auth && identity == null || settings.permissions && policy == null) {
            throw new IllegalStateException("File Center requires identity and permission providers when authorization is enabled");
        }
    }

    String user() {
        if (!settings.auth) {
            return "anonymous";
        }
        String user = identity.currentUserId();
        if (user == null || user.trim().isEmpty()) {
            throw new ApiException(401, "请先登录");
        }
        return user;
    }

    String admin(boolean content) {
        if (identity == null || identity.currentUserId() == null || !identity.hasPermission("fileCenter:admin")
                || content && !identity.hasPermission("fileCenter:download")) {
            throw new ApiException(403, "没有文件管理权限");
        }
        return identity.currentUserId();
    }

    void check(String user, Action action, String scene, String business, String problem) {
        if (!allows(user, action, scene, business, problem)) {
            throw new ApiException(403, "没有该业务附件的操作权限");
        }
    }

    boolean allows(String user, Action action, String scene, String business, String problem) {
        return !settings.permissions || policy.allowed(user, action, scene, business, problem);
    }

    void requireOwner(Map<String, Object> row, String actor) {
        if (!actor.equals(row.get("owner_id"))) {
            throw new ApiException(403, "此任务属于其他用户");
        }
    }

    void checkTask(Map<String, Object> row, String actor, Action action) {
        requireOwner(row, actor);
        check(actor, action, text(row, "scene"), text(row, "business_id"), text(row, "problem_id"));
    }

    void checkContext(Map<String, Object> file, String scene, String business, String problem) {
        if (!scene.equals(file.get("scene")) || !business.equals(file.get("business_id"))
                || !problem.equals(file.get("problem_id")) || "TRASH".equals(file.get("status"))) {
            throw new ApiException(404, "附件不存在或已失效");
        }
    }

    StoredFile resolve(String owner, String scene, String business, String problem, String reference, Action action) {
        check(owner, action, scene, business, problem);
        if (reference.startsWith("fc:")) {
            Map<String, Object> file = db.row("fc_file", FileSupport.fileId(reference), false);
            checkContext(file, scene, business, problem);
            if ("UNBOUND".equals(file.get("status"))) {
                requireOwner(file, owner);
            }
            return stored(file);
        }
        if (policy == null) {
            throw new ApiException(404, "找不到附件");
        }
        return policy.legacy(scene, business, problem, reference);
    }

    StoredFile stored(Map<String, Object> file) {
        if ("TRASH".equals(file.get("status"))) {
            throw new ApiException(410, "文件已删除");
        }
        Map<String, Object> object = db.row("fc_file_object", text(file, "object_id"), false);
        return new StoredFile(text(object, "provider"), text(object, "storage_key"), text(file, "file_name"),
                FileStore.number(file, "size_bytes"));
    }
}
