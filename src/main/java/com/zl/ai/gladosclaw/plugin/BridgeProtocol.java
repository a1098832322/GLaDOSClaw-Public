package com.zl.ai.gladosclaw.plugin;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.UUID;

/**
 * JSON-RPC 风格桥接协议定义。
 * 用于与 Node.js 子进程插件通信。
 */
public class BridgeProtocol {

    public static final ObjectMapper MAPPER = new ObjectMapper()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Request {
        public String id;
        public String method;
        public Map<String, Object> params;

        public Request() {}

        public Request(String method, Map<String, Object> params) {
            this.id = UUID.randomUUID().toString();
            this.method = method;
            this.params = params;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Response {
        public String id;
        public Map<String, Object> result;
        public ErrorInfo error;

        public boolean isError() { return error != null; }
        public boolean isSuccess() { return error == null; }
    }

    /** Bridge 主动推送的事件（没有 request id）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Event {
        public String event;
        public Map<String, Object> payload;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ErrorInfo {
        public int code;
        public String message;
    }

    /** 协议方法名常量 */
    public static final String METHOD_PING       = "health.ping";
    public static final String METHOD_TOOL_LIST   = "tool.list";
    public static final String METHOD_TOOL_EXEC   = "tool.execute";
    public static final String METHOD_HOOK_INVOKE = "hook.invoke";
    public static final String METHOD_CONFIG_GET  = "config.get";
    public static final String METHOD_CONFIG_SET  = "config.set";
    public static final String METHOD_CHANNEL_LIST = "channel.list";
    public static final String METHOD_CHANNEL_START = "channel.start";
    public static final String METHOD_CHANNEL_STOP = "channel.stop";
    public static final String METHOD_CHANNEL_SEND = "channel.send";
    /** 插件媒体能力协商（FR-BOT-M03）；旧插件返回 unknown method 时核心退化为纯文本。 */
    public static final String METHOD_CHANNEL_CAPABILITIES = "channel.capabilities";
}
