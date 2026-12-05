package com.zl.ai.gladosclaw.providers.media;

import com.fasterxml.jackson.databind.JsonNode;
import com.zl.ai.gladosclaw.runtime.CancellationToken;

/** Code adapter contract. Context is JSON; credentials are supplied only at execution time. */
public interface MediaAdapterPlugin {
    MediaAdapterPack describe();
    default JsonNode prepare(String operation, JsonNode context) throws Exception { return context; }
    JsonNode submit(String operation, JsonNode context, Connection connection, CancellationToken token) throws Exception;
    default JsonNode query(String operation, JsonNode context, Connection connection, CancellationToken token) throws Exception {
        throw new UnsupportedOperationException("此媒体插件未实现 query");
    }
    default JsonNode outputs(String operation, JsonNode context, Connection connection, CancellationToken token) throws Exception { return context.path("response"); }
    default void cancel(String operation, JsonNode context, Connection connection) throws Exception {}
    record Connection(String apiBase, String apiKey) {}
}
