package com.zl.ai.gladosclaw.knowledge.adapter;

/** 连通性探测结果：连接是否成功 + 耗时，供 {@code POST /store/test} 展示。 */
public record StoreProbe(boolean success, long elapsedMs, String message) {

    public static StoreProbe ok(long elapsedMs) {
        return new StoreProbe(true, elapsedMs, "");
    }

    public static StoreProbe failed(long elapsedMs, String message) {
        return new StoreProbe(false, elapsedMs, message == null ? "" : message);
    }
}
