package com.filecenter.core;

/** The host resolves a stable user ID from its authenticated principal. */
public interface FileIdentityProvider {
    String currentUserId();
    boolean hasPermission(String permission);
}
