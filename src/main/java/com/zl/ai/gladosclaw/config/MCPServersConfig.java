package com.zl.ai.gladosclaw.config;

import lombok.Getter;
import lombok.Setter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Getter
@Setter
/**
 * MCP 服务器配置
 * 
 * 管理多个 MCP 服务器的连接配置
 */
public class MCPServersConfig {

    /** MCP 请求默认超时时间（毫秒），配置对象和 Web API 共用。 */
    public static final int DEFAULT_TIMEOUT_MS = 30_000;

    private boolean enabled;
    private List<MCPServerConfig> servers;

    /**
     * stdio command 白名单策略模式（SEC-P2-05）：
     * {@code auto}（默认，按暴露面自动分级）/ {@code strict} / {@code off}。
     */
    private String commandPolicy;

    /** 追加允许的可执行文件名（在内置白名单之外）。 */
    private List<String> allowedCommands;

    /** 追加允许的可执行文件目录。 */
    private List<String> allowedCommandDirs;

    public MCPServersConfig() {
        this.enabled = false;
        this.servers = new ArrayList<>();
    }

    /**
     * 单个 MCP 服务器配置
     */
    public static class MCPServerConfig {
        /** 服务器名称（唯一标识） */
        @Getter
        @Setter
        private String name;
        /** 服务器描述 */
        @Getter
        @Setter
        private String description;
        /**
         * 传输类型：sse、streamable-http 或 stdio，默认 sse。
         * - sse：通过 HTTP SSE 长连接，需要配置 endpoint
         * - streamable-http：通过 HTTP POST 直接发送请求，需要配置 endpoint（MCP 2025-03-26）
         * - stdio：通过子进程 stdin/stdout 通信，需要配置 command
         */
        @Getter
        private String type;
        /** SSE 模式的服务器端点 URL */
        @Getter
        @Setter
        private String endpoint;
        /** SSE 模式的 API Key（可选） */
        @Getter
        @Setter
        private String apiKey;
        /** Stdio 模式的可执行命令（如 "npx", "python3", "node"） */
        @Getter
        @Setter
        private String command;
        /** Stdio 模式的命令参数列表 */
        @Getter
        @Setter
        private List<String> args;
        /** Stdio 模式的额外环境变量 */
        @Getter
        private Map<String, String> env;
        /** 是否启用 */
        @Getter
        @Setter
        private boolean enabled;
        /** 请求超时时间（毫秒） */
        @Getter
        @Setter
        private int timeout;

        public MCPServerConfig() {
            this.type = "sse";
            this.enabled = true;
            this.timeout = DEFAULT_TIMEOUT_MS;
        }

        public void setType(String type) {
            if (type == null || type.isBlank()) {
                this.type = "sse";
                return;
            }
            if (!"sse".equalsIgnoreCase(type) && !"streamable-http".equalsIgnoreCase(type)
                    && !"stdio".equalsIgnoreCase(type)) {
                throw new IllegalArgumentException("Unsupported MCP transport type: " + type);
            }
            this.type = type.toLowerCase(java.util.Locale.ROOT);
        }

        public void setEnv(Map<String, String> env) {
            this.env = env;
        }

        /**
         * 判断是否为 stdio 传输类型
         */
        public boolean isStdio() {
            return "stdio".equalsIgnoreCase(type);
        }

        /**
         * 判断是否为 streamable-http 传输类型
         */
        public boolean isStreamableHttp() {
            return "streamable-http".equalsIgnoreCase(type);
        }
    }
}
