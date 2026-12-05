package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.net.ProxySupport;
import okhttp3.OkHttpClient;

import java.util.concurrent.TimeUnit;

/** Shared OkHttp connection pool for outbound tool calls. */
final class ToolHttpClient {
    private static final OkHttpClient SHARED = ProxySupport.apply(new OkHttpClient.Builder()).build();

    private ToolHttpClient() {}

    static OkHttpClient withTimeouts(long connectSeconds, long readSeconds, long writeSeconds) {
        return SHARED.newBuilder()
                .connectTimeout(connectSeconds, TimeUnit.SECONDS)
                .readTimeout(readSeconds, TimeUnit.SECONDS)
                .writeTimeout(writeSeconds, TimeUnit.SECONDS)
                .build();
    }
}
