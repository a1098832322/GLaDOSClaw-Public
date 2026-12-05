package com.zl.ai.gladosclaw.providers.media;

import lombok.Data;

/** Immutable-by-convention package snapshot, copied at bind and execution time. */
@Data
public class MediaAdapterBinding {
    private String id;
    private String operation;
    private MediaAdapterPack snapshot;

    public MediaAdapterPack.Operation selected() {
        if (snapshot == null || snapshot.getOperations() == null
                || !snapshot.getOperations().containsKey(operation)) {
            throw new IllegalArgumentException("媒体适配包或操作不存在，请重新选择适配包");
        }
        return snapshot.getOperations().get(operation);
    }

    public boolean custom() { return snapshot != null && !"builtin".equals(snapshot.getKind()); }
    public boolean asynchronous() { return selected().getPoll() != null; }
}
