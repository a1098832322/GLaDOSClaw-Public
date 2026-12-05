package com.zl.ai.gladosclaw.knowledge.adapter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseException;
import com.zl.ai.gladosclaw.net.ProxySupport;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

/**
 * 向量库适配器共用的传输、编解码工具。独立于 {@code providers.adapter} 包，
 * 避免知识库模块与生图/对话 Provider 模块产生跨模块耦合。
 */
public final class VectorStoreAdapterSupport {

    public static final ObjectMapper MAPPER = new ObjectMapper();

    public static final OkHttpClient CLIENT = ProxySupport.apply(new OkHttpClient.Builder())
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build();

    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    private VectorStoreAdapterSupport() {
    }

    public static String joinUrl(String base, String path) {
        String b = base == null ? "" : base.trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        return b + path;
    }

    /** 排除凭证/查询参数，避免日志泄露。 */
    public static String safeEndpoint(String endpoint) {
        try {
            java.net.URI uri = java.net.URI.create(endpoint);
            String host = uri.getHost();
            if (host == null) return "<invalid-endpoint>";
            String authority = host.contains(":") ? "[" + host + "]" : host;
            if (uri.getPort() >= 0) authority += ":" + uri.getPort();
            String path = uri.getRawPath() == null ? "" : uri.getRawPath();
            return uri.getScheme() + "://" + authority + path;
        } catch (RuntimeException e) {
            return "<invalid-endpoint>";
        }
    }

    public static RequestBody jsonBody(Object body) throws KnowledgeBaseException {
        try {
            return RequestBody.create(MAPPER.writeValueAsBytes(body), JSON);
        } catch (IOException e) {
            throw new KnowledgeBaseException("serialize_error", "请求体序列化失败: " + e.getMessage(), false, e);
        }
    }

    public static Response execute(Request request) throws KnowledgeBaseException {
        try {
            return CLIENT.newCall(request).execute();
        } catch (IOException e) {
            throw new KnowledgeBaseException("network_error",
                    "连接向量库失败 (" + safeEndpoint(request.url().toString()) + "): " + e.getMessage(), true, e);
        }
    }

    public static String readBodyText(Response response) throws KnowledgeBaseException {
        try {
            return response.body() != null ? response.body().string() : "";
        } catch (IOException e) {
            throw new KnowledgeBaseException("read_body_error", "读取响应体失败: " + e.getMessage(), true, e);
        }
    }

    public static String preview(String text) {
        if (text == null) return "";
        return text.length() > 300 ? text.substring(0, 300) + "…" : text;
    }
}
