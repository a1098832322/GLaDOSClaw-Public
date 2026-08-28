package com.zl.ai.gladosclaw.plugin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Persists user overrides for plugin activation without modifying plugin
 * packages or their openclaw.plugin.json manifests.
 */
public final class PluginStateStore {

    private static final String STATE_FILE = "plugins-state.json";
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("plugin");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Path statePath;
    private final Map<String, Boolean> enabledOverrides = new ConcurrentHashMap<>();

    public PluginStateStore(String workspace) {
        this.statePath = Paths.get(workspace, STATE_FILE);
        load();
    }

    /** Returns the explicit user choice, if one exists. */
    public Optional<Boolean> getEnabledOverride(String pluginId) {
        if (pluginId == null || pluginId.isBlank()) return Optional.empty();
        return Optional.ofNullable(enabledOverrides.get(pluginId));
    }

    public void setEnabled(String pluginId, boolean enabled) {
        if (pluginId == null || pluginId.isBlank()) return;
        enabledOverrides.put(pluginId, enabled);
        save();
    }

    public void remove(String pluginId) {
        if (pluginId == null || pluginId.isBlank()) return;
        if (enabledOverrides.remove(pluginId) != null) save();
    }

    Path getStatePath() {
        return statePath;
    }

    private void load() {
        JsonNode root = AtomicJsonStore.readJsonOrNull(statePath, MAPPER, JsonNode.class);
        if (root == null || !root.isObject()) return;
        JsonNode plugins = root.get("plugins");
        if (plugins == null || !plugins.isObject()) return;

        plugins.fields().forEachRemaining(entry -> {
            JsonNode enabled = entry.getValue().get("enabled");
            if (enabled != null && enabled.isBoolean()) {
                enabledOverrides.put(entry.getKey(), enabled.booleanValue());
            }
        });
    }

    private synchronized void save() {
        ObjectNode root = MAPPER.createObjectNode();
        ObjectNode plugins = root.putObject("plugins");
        enabledOverrides.forEach((id, enabled) -> plugins.putObject(id).put("enabled", enabled));
        try {
            AtomicJsonStore.write(statePath, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root));
        } catch (IOException e) {
            // The in-memory state remains valid for the current process. A
            // warning makes the persistence failure visible without breaking
            // plugin enable/disable operations.
            logger.error("Failed to persist plugin state", Map.of(
                    "path", statePath.toString(),
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()
            ));
        }
    }
}
