package com.zl.ai.gladosclaw.providers;

import com.zl.ai.gladosclaw.net.ProxySupport;
import okhttp3.ConnectionPool;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 流式传输方式选择（需求 §8）。
 *
 * <p>按 Provider 配置决定 OkHttp 使用的协议：{@code auto} 交给 OkHttp 协商，
 * {@code http1}/{@code http2} 强制单一协议。本地 HTTP/2 传输失败时，
 * {@code auto} 模式可一次性切到独立的 HTTP/1.1 客户端——<b>独立连接池</b>，
 * 避免复用已经损坏的 HTTP/2 连接。</p>
 */
public final class StreamTransportSelector {

    private final StreamRecoveryConfig config;
    private final int connectTimeoutSeconds;
    private final int readTimeoutSeconds;
    private OkHttpClient http1Fallback;

    public StreamTransportSelector(StreamRecoveryConfig config, int connectTimeoutSeconds,
                                   int readTimeoutSeconds) {
        this.config = config == null ? StreamRecoveryConfig.defaults() : config;
        this.connectTimeoutSeconds = connectTimeoutSeconds;
        this.readTimeoutSeconds = readTimeoutSeconds;
    }

    /** 按配置构建主客户端（每个 Provider 实例一个，含独立连接池）。 */
    public OkHttpClient buildPrimary() {
        return build(config.transport());
    }

    /**
     * 取得 HTTP/1.1 回退客户端（惰性创建，独立连接池）。
     *
     * <p>仅 {@code auto} 模式可用：显式 {@code http2} 表示管理员要求 HTTP/2，
     * 显式 {@code http1} 本来就在用 HTTP/1.1。</p>
     */
    public OkHttpClient http1Fallback() {
        if (config.transport() != StreamRecoveryConfig.Transport.AUTO) {
            throw new IllegalStateException("当前 streamTransport=" + config.transport().wireValue()
                    + "，不允许 HTTP/1.1 回退");
        }
        if (http1Fallback == null) {
            http1Fallback = build(StreamRecoveryConfig.Transport.HTTP1);
        }
        return http1Fallback;
    }

    /** 是否允许 HTTP/1.1 回退（需求 §8.2）。 */
    public boolean fallbackAvailable() {
        return config.transport() == StreamRecoveryConfig.Transport.AUTO;
    }

    private OkHttpClient build(StreamRecoveryConfig.Transport transport) {
        OkHttpClient.Builder builder = ProxySupport.apply(new OkHttpClient.Builder())
                .connectTimeout(connectTimeoutSeconds, TimeUnit.SECONDS)
                .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .connectionPool(new ConnectionPool(5, 5, TimeUnit.MINUTES));
        switch (transport) {
            case HTTP1 -> builder.protocols(List.of(Protocol.HTTP_1_1));
            case HTTP2 -> builder.protocols(List.of(Protocol.HTTP_2, Protocol.HTTP_1_1));
            case AUTO -> { /* 交给 OkHttp 协商 */ }
        }
        return builder.build();
    }

    /** 清理连接池：回退或熔断时隔离已经损坏的连接。 */
    public static void evictConnections(OkHttpClient client) {
        if (client == null) return;
        client.connectionPool().evictAll();
    }
}
