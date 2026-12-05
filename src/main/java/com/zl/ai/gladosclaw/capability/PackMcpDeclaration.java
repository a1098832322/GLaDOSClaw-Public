package com.zl.ai.gladosclaw.capability;

import com.zl.ai.gladosclaw.config.MCPServersConfig;
import com.zl.ai.gladosclaw.tools.ToolInvocationPolicy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Optional, allow-listed MCP declarations and their explicit per-server consent. */
public final class PackMcpDeclaration {
    private PackMcpDeclaration() {}

    /** Parse only the transport fields already supported by MCPManager; never add executables. */
    public static List<MCPServersConfig.MCPServerConfig> read(CapabilityPack.Loaded pack) {
        if (pack == null) return List.of();
        var manifest = pack.manifest();
        List<MCPServersConfig.MCPServerConfig> servers = new ArrayList<>();
        for (Map<String, Object> raw : manifest.getMcpServers()) {
            if (raw == null || raw.get("name") == null) continue;
            String name = String.valueOf(raw.get("name")).trim();
            if (!name.matches("[a-z0-9-]{2,32}")) continue;
            MCPServersConfig.MCPServerConfig server = new MCPServersConfig.MCPServerConfig();
            server.setName(name);
            server.setDescription(String.valueOf(raw.getOrDefault("description", "")));
            server.setType(String.valueOf(raw.getOrDefault("type", "streamable-http")));
            server.setEndpoint(String.valueOf(raw.getOrDefault("endpoint", "")));
            server.setEnabled(true);
            if (raw.containsKey("timeout")) server.setTimeout(Integer.parseInt(String.valueOf(raw.get("timeout"))));
            servers.add(server);
        }
        return servers;
    }

    /** SessionMetadata owns consent persistence; this helper never accepts model-authored consents. */
}
