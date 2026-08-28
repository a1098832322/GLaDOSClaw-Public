package com.zl.ai.gladosclaw.plugin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

/**
 * 插件发现和加载器。
 * 扫描工作区、内置和全局路径，发现包含 openclaw.plugin.json 的插件目录。
 */
public class PluginLoader {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("plugin");
    private static final String MANIFEST_FILE = "openclaw.plugin.json";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Path workspaceDir;
    private final Path globalDir;
    private final List<Path> extraDirs;

    public PluginLoader(String workspace) {
        this.workspaceDir = Path.of(workspace, "plugins");
        this.globalDir = Path.of(System.getProperty("user.home"), ".glados", "plugins");
        this.extraDirs = new ArrayList<>();
    }

    /** 添加额外的插件搜索目录 */
    public void addExtraDir(Path dir) {
        extraDirs.add(dir);
    }

    /**
     * 扫描所有插件目录，返回发现的插件清单列表。
     * @return 已发现但尚未加载的 PluginEntry 列表
     */
    public List<PluginEntry> discover() {
        List<PluginEntry> entries = new ArrayList<>();
        Set<String> seenIds = new HashSet<>();

        // 按优先级：workspace > global > extra
        scanDirectory(workspaceDir, entries, seenIds);
        // OpenClaw 原生安装目录：允许直接复用已安装的官方插件，而不要求
        // 用户再复制一份到 GLaDOSClaw 的插件目录。
        scanDirectory(Path.of(workspaceDir.getParent().toString(), ".openclaw", "extensions"), entries, seenIds);
        scanDirectory(Path.of(System.getProperty("user.home"), ".openclaw", "extensions"), entries, seenIds);
        scanDirectory(Path.of(System.getProperty("user.home"), ".qclaw", "plugins"), entries, seenIds);
        scanDirectory(globalDir, entries, seenIds);
        for (Path extra : extraDirs) {
            scanDirectory(extra, entries, seenIds);
        }

        logger.info("Plugin discovery complete", Map.of("found", entries.size()));
        return entries;
    }

    /**
     * 重新扫描并返回新增或被修改的插件。
     */
    public List<PluginEntry> rediscover(Collection<PluginEntry> existing) {
        Set<String> existingIds = new HashSet<>();
        for (PluginEntry e : existing) existingIds.add(e.getId());

        List<PluginEntry> newEntries = discover();
        List<PluginEntry> result = new ArrayList<>();
        for (PluginEntry entry : newEntries) {
            if (!existingIds.contains(entry.getId())) {
                result.add(entry);
            }
        }
        return result;
    }

    /**
     * 加载单个插件（校验清单 + 读取配置）。
     */
    public PluginEntry load(PluginEntry entry) {
        try {
            // 1. 校验清单
            Path manifestPath = entry.getPluginDir().resolve(MANIFEST_FILE);
            if (!Files.exists(manifestPath)) {
                entry.setState(PluginEntry.State.ERROR);
                entry.setError("Missing " + MANIFEST_FILE);
                return entry;
            }
            PluginManifest manifest = PluginManifest.load(manifestPath);
            if (!manifest.isValid()) {
                entry.setState(PluginEntry.State.ERROR);
                entry.setError("Invalid manifest: id and name are required");
                return entry;
            }
            fillPackageVersion(manifest, entry.getPluginDir());
            entry.setManifest(manifest);
            entry.setState(PluginEntry.State.VALIDATED);

            // 2. 加载插件配置
            Path configPath = entry.getPluginDir().resolve("config.json");
            if (Files.exists(configPath)) {
                String configJson = Files.readString(configPath);
                @SuppressWarnings("unchecked")
                Map<String, Object> config = new com.fasterxml.jackson.databind.ObjectMapper()
                        .readValue(configJson, Map.class);
                entry.setConfig(config);
            }

            entry.setLoadTime(java.time.Instant.now());
            entry.setState(PluginEntry.State.LOADED);
            logger.info("Plugin loaded", Map.of("id", entry.getId(), "name", entry.getDisplayName(),
                    "version", entry.getVersion(), "type", entry.getTypeLabel()));
        } catch (IOException e) {
            entry.setState(PluginEntry.State.ERROR);
            entry.setError("Failed to load: " + e.getMessage());
            logger.error("Plugin load failed", Map.of("id", entry.getId(), "error", e.getMessage()));
        }
        return entry;
    }

    // ---- 内部方法 ----

    private void scanDirectory(Path dir, List<PluginEntry> result, Set<String> seenIds) {
        if (dir == null || !Files.isDirectory(dir)) return;

        try (Stream<Path> stream = Files.list(dir)) {
            stream.filter(Files::isDirectory).forEach(subDir -> {
                Path manifestPath = subDir.resolve(MANIFEST_FILE);
                if (Files.exists(manifestPath)) {
                    try {
                        PluginManifest manifest = PluginManifest.load(manifestPath);
                        if (manifest.isValid() && seenIds.add(manifest.getId())) {
                            fillPackageVersion(manifest, subDir);
                            PluginEntry entry = new PluginEntry(manifest.getId(), subDir);
                            entry.setManifest(manifest);
                            entry.setState(PluginEntry.State.VALIDATED);
                            result.add(entry);
                        }
                    } catch (IOException e) {
                        logger.warn("Failed to read plugin manifest", Map.of(
                                "dir", subDir.toString(), "error", e.getMessage()));
                    }
                }
            });
        } catch (IOException e) {
            logger.warn("Failed to scan plugin directory", Map.of(
                    "dir", dir.toString(), "error", e.getMessage()));
        }
    }

    /** 官方 OpenClaw 清单通常没有 version，版本位于 package.json。 */
    private static void fillPackageVersion(PluginManifest manifest, Path pluginDir) {
        if (manifest.getVersion() != null && !manifest.getVersion().isBlank()) return;
        Path packageJson = pluginDir.resolve("package.json");
        if (!Files.isRegularFile(packageJson)) return;
        try {
            JsonNode version = MAPPER.readTree(Files.readString(packageJson)).get("version");
            if (version != null && version.isTextual() && !version.asText().isBlank()) {
                manifest.setVersion(version.asText());
            }
        } catch (Exception e) {
            logger.debug("Failed to read plugin package version", Map.of("dir", pluginDir.toString(),
                    "error", String.valueOf(e.getMessage())));
        }
    }

    /** 判断目录是否为 Node.js 插件（存在 package.json + openclaw.plugin.json） */
    public static boolean isNodePlugin(Path pluginDir) {
        return Files.exists(pluginDir.resolve("package.json"))
                && Files.exists(pluginDir.resolve("openclaw.plugin.json"));
    }

    /** 获取工作区插件目录 */
    public Path getWorkspacePluginDir() { return workspaceDir; }
}
