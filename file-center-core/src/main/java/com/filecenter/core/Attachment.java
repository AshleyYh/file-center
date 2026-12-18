package com.filecenter.core;

/** A business-selected attachment. Legacy references must be resolved by the host. */
public final class Attachment {
    public final String problemId;
    public final String reference;
    public final String name;

    public Attachment(String problemId, String reference, String name) {
        this.problemId = problemId;
        this.reference = reference;
        this.name = name;
    }
}
