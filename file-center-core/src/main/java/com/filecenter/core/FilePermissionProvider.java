package com.filecenter.core;

import java.util.List;

/** Business authorization and attachment selection always run in the host application. */
public interface FilePermissionProvider {
    enum Action { UPLOAD, BIND, DOWNLOAD, PREVIEW, PACKAGE, REUSE }

    boolean allowed(String userId, Action action, String scene, String businessId, String problemId);

    default StoredFile legacy(String scene, String businessId, String problemId, String reference) {
        throw new ApiException(404, "找不到附件");
    }

    default List<Attachment> attachments(String scene, String businessId) {
        throw new ApiException(400, "该业务未启用打包下载");
    }

    /** The name is captured once with the authorized attachment list. */
    default String packageName(String scene, String businessId) {
        return "附件包.zip";
    }

    /** Final guard for applications with pre-existing references outside the file center. */
    default boolean isReferenced(String fileId) {
        return false;
    }
}
