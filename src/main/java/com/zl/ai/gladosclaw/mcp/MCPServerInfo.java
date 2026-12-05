package com.zl.ai.gladosclaw.mcp;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import com.zl.ai.gladosclaw.extension.ExtensionHealth;
import lombok.Getter;
import lombok.Setter;

/**
 * MCP 服务器信息
 * 
 * 存储 MCP Server 的元信息和能力
 */
public class MCPServerInfo {

    @Getter
    @Setter
    private String name;
    @Getter
    @Setter
    private String version;
    @Getter
    @Setter
    private String protocolVersion;
    @Getter
    private Map<String, Object> capabilities;
    @Getter
    @Setter
    private List<ToolInfo> tools;
    @Getter
    @Setter
    private List<ResourceInfo> resources;
    @Getter
    @Setter
    private List<PromptInfo> prompts;
    @Getter
    private ExtensionHealth health = ExtensionHealth.unknown();

    public MCPServerInfo() {
        this.capabilities = new HashMap<>();
        this.tools = new ArrayList<>();
        this.resources = new ArrayList<>();
        this.prompts = new ArrayList<>();
    }

    // Getters and Setters

    public void setCapabilities(Map<String, Object> capabilities) {
        this.capabilities = capabilities;
    }

    public void setHealth(ExtensionHealth health) {
        this.health = health == null ? ExtensionHealth.unknown() : health;
    }

    /**
     * 工具信息
     */
    public static class ToolInfo {
        @Getter
        @Setter
        private String name;
        @Getter
        @Setter
        private String description;
        @Getter
        private Map<String, Object> inputSchema;

        public ToolInfo() {
        }

        public ToolInfo(String name, String description, Map<String, Object> inputSchema) {
            this.name = name;
            this.description = description;
            this.inputSchema = inputSchema;
        }

        public void setInputSchema(Map<String, Object> inputSchema) {
            this.inputSchema = inputSchema;
        }
    }

    @Getter
    @Setter
    /**
     * 资源信息
     */
    public static class ResourceInfo {
        private String uri;
        private String name;
        private String description;
        private String mimeType;

        public ResourceInfo() {
        }

    }

    @Getter
    @Setter
    /**
     * 提示词模板信息
     */
    public static class PromptInfo {
        private String name;
        private String description;
        private List<ArgumentInfo> arguments;

        public PromptInfo() {
            this.arguments = new ArrayList<>();
        }

    }

    @Getter
    @Setter
    /**
     * 参数信息
     */
    public static class ArgumentInfo {
        private String name;
        private String description;
        private boolean required;

        public ArgumentInfo() {
        }

    }
}
