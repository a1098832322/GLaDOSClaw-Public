package com.zl.ai.gladosclaw.multiagent;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 智能体注册中心
 * <p>
 * 管理持久化智能体定义的 CRUD 操作。
 * 智能体数据以 JSON 文件形式存储在 {@code <workspace>/agents/} 目录下。
 * 使用 ConcurrentHashMap 作为内存缓存，保证线程安全。
 * </p>
 */
public class AgentRegistry {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("multiagent");

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    /** 智能体 JSON 文件存储目录 */
    private final Path agentsDir;

    /** 内存缓存：agentId -> AgentDefinition */
    private final ConcurrentHashMap<String, AgentDefinition> cache = new ConcurrentHashMap<>();

    /**
     * 构造注册中心。
     *
     * @param workspacePath 工作空间根路径
     */
    public AgentRegistry(String workspacePath) {
        this.agentsDir = Paths.get(workspacePath, "agents");
    }

    /**
     * 从磁盘扫描并加载所有智能体定义到缓存。
     *
     * @return 加载的智能体数量
     */
    public int initialize() {
        cache.clear();
        if (!Files.exists(agentsDir)) {
            return 0;
        }

        File[] files = agentsDir.toFile().listFiles((d, name) -> name.endsWith(".json"));
        if (files == null || files.length == 0) {
            return 0;
        }

        int count = 0;
        for (File file : files) {
            try {
                AgentDefinition def = loadFromFile(file);
                if (def != null && def.getId() != null) {
                    cache.put(def.getId(), def);
                    count++;
                }
            } catch (IOException e) {
                logger.warn("Failed to load agent definition", Map.of("file", file.getName(), "error", e.getMessage()));
            }
        }

        logger.info("Agent registry initialized", Map.of("count", count, "dir", agentsDir.toString()));
        return count;
    }

    /**
     * 注册新智能体。
     *
     * @param agent 智能体定义
     * @throws IllegalArgumentException 如果 ID 已存在
     * @throws IOException              如果保存失败
     */
    public AgentDefinition create(AgentDefinition agent) throws IOException {
        if (agent.getId() == null || agent.getId().isBlank()) {
            throw new IllegalArgumentException("Agent ID is required");
        }
        validateAgentId(agent.getId());
        if (cache.containsKey(agent.getId())) {
            throw new IllegalArgumentException("Agent already exists: " + agent.getId());
        }

        agent.setCreatedAt(System.currentTimeMillis());
        agent.setUpdatedAt(System.currentTimeMillis());
        if (agent.getSessionKey() == null || agent.getSessionKey().isEmpty()) {
            agent.setSessionKey("agent:" + agent.getId());
        }

        save(agent);
        // 创建智能体独立的 SOUL 目录
        ensureAgentDirectory(agent);

        cache.put(agent.getId(), agent);
        logger.info("Agent created", Map.of("id", agent.getId(), "name", agent.getName()));
        return agent;
    }

    /**
     * 更新已有智能体。
     *
     * @param agent 智能体定义
     * @throws IllegalArgumentException 如果 ID 不存在
     * @throws IOException              如果保存失败
     */
    public AgentDefinition update(AgentDefinition agent) throws IOException {
        if (agent.getId() == null || !cache.containsKey(agent.getId())) {
            throw new IllegalArgumentException("Agent not found: " + agent.getId());
        }
        validateAgentId(agent.getId());

        agent.setUpdatedAt(System.currentTimeMillis());
        save(agent);
        cache.put(agent.getId(), agent);
        logger.info("Agent updated", Map.of("id", agent.getId(), "name", agent.getName()));
        return agent;
    }

    /**
     * 删除智能体及其工作空间目录。
     *
     * @param agentId 智能体 ID
     * @return 是否成功删除
     */
    public boolean delete(String agentId) throws IOException {
        validateAgentId(agentId);
        AgentDefinition agent = cache.get(agentId);
        if (agent == null) {
            return false;
        }

        // P1-MA-02：删除工作目录前校验路径必须位于 agents 根目录内，
        // 防止被篡改的 AgentDefinition.workspacePath 导致递归删除任意目录。
        Path agentDir = null;
        if (agent.getWorkspacePath() != null && !agent.getWorkspacePath().isBlank()) {
            agentDir = Paths.get(agent.getWorkspacePath()).toAbsolutePath().normalize();
            if (!isSafeAgentDir(agentDir)) {
                logger.warn("Refusing to delete agent with unsafe workspace path", Map.of(
                        "id", agentId,
                        "path", agent.getWorkspacePath()));
                throw new IOException("Unsafe agent workspace path, refusing to delete: "
                        + agent.getWorkspacePath());
            }
        }

        cache.remove(agentId);

        // 删除 JSON 文件
        File jsonFile = getAgentFile(agentId);
        if (jsonFile.exists()) {
            Files.deleteIfExists(jsonFile.toPath());
        }

        // 删除智能体工作目录（已通过安全校验）
        if (agentDir != null && Files.exists(agentDir)) {
            deleteDirectory(agentDir.toFile());
        }

        logger.info("Agent deleted", Map.of("id", agentId, "name", agent.getName()));
        return true;
    }

    /**
     * 校验智能体工作目录是否允许删除（P1-MA-02）。
     *
     * <p>必须满足：位于 {@code <workspace>/agents} 目录内；不等于 agents 根目录；
     * 不是磁盘根目录；解析真实路径（防符号链接逃逸）后仍在 agents 根目录内。</p>
     */
    private boolean isSafeAgentDir(Path agentDir) {
        Path root = agentsDir.toAbsolutePath().normalize();
        if (agentDir.equals(root)) {
            return false; // 不得删除 agents 根目录
        }
        if (agentDir.getParent() == null) {
            return false;
        }
        // 磁盘根目录保护
        if (agentDir.getRoot() != null && agentDir.equals(agentDir.getRoot())) {
            return false;
        }
        try {
            Path realRoot = Files.exists(root) ? root.toRealPath() : root;
            Path realDir = Files.exists(agentDir) ? agentDir.toRealPath() : agentDir;
            return realDir.startsWith(realRoot);
        } catch (IOException e) {
            logger.warn("Failed to resolve agent dir for safety check", Map.of(
                    "path", agentDir.toString(), "error", e.getMessage()));
            return false;
        }
    }

    /**
     * 根据 ID 获取智能体。
     */
    public AgentDefinition get(String agentId) {
        return cache.get(agentId);
    }

    /**
     * 列出所有已注册的智能体（按名称排序）。
     */
    public List<AgentDefinition> listAll() {
        List<AgentDefinition> list = new ArrayList<>(cache.values());
        list.sort(Comparator.comparing(a -> a.getName() != null ? a.getName() : ""));
        return list;
    }

    /**
     * 检查智能体是否存在。
     */
    public boolean exists(String agentId) {
        return cache.containsKey(agentId);
    }

    /**
     * 获取已注册智能体数量。
     */
    public int count() {
        return cache.size();
    }

    /**
     * 根据名称查找智能体（模糊匹配）。
     */
    public List<AgentDefinition> findByName(String name) {
        if (name == null || name.isBlank()) {
            return List.of();
        }
        String lower = name.toLowerCase();
        return cache.values().stream()
                .filter(a -> a.getName() != null && a.getName().toLowerCase().contains(lower))
                .collect(java.util.stream.Collectors.toList());
    }

    /**
     * 获取存储目录路径。
     */
    public String getAgentsDir() {
        return agentsDir.toString();
    }

    // -------------------------------------------------------------------------
    // Private helpers
    // -------------------------------------------------------------------------

    private File getAgentFile(String agentId) {
        validateAgentId(agentId);
        return agentsDir.resolve(agentId + ".json").toFile();
    }

    private static void validateAgentId(String agentId) {
        if (!WebUtils.isValidIdentifier(agentId)) {
            throw new IllegalArgumentException("Invalid agent ID");
        }
    }

    private void save(AgentDefinition agent) throws IOException {
        if (!Files.exists(agentsDir)) {
            Files.createDirectories(agentsDir);
        }
        File file = getAgentFile(agent.getId());
        // P1-PERSIST-02：原子写入（临时文件 + fsync + 原子替换 + .bak 备份）
        String json = OBJECT_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(agent);
        com.zl.ai.gladosclaw.util.AtomicJsonStore.write(file.toPath(), json);
    }

    private AgentDefinition loadFromFile(File file) throws IOException {
        // P1-PERSIST-02：主文件损坏时回退 .bak 备份
        AgentDefinition agent = com.zl.ai.gladosclaw.util.AtomicJsonStore.readJsonOrNull(
                file.toPath(), OBJECT_MAPPER, AgentDefinition.class);
        if (agent == null) {
            throw new IOException("Agent file unreadable: " + file.getName());
        }
        return agent;
    }

    /**
     * 创建智能体的独立工作目录，包含默认 SOUL.md。
     */
    private void ensureAgentDirectory(AgentDefinition agent) throws IOException {
        Path agentDir;
        if (agent.getWorkspacePath() != null && !agent.getWorkspacePath().isBlank()) {
            agentDir = Paths.get(agent.getWorkspacePath());
        } else {
            agentDir = agentsDir.resolve(agent.getId());
            agent.setWorkspacePath(agentDir.toString());
            save(agent);
        }

        if (!Files.exists(agentDir)) {
            Files.createDirectories(agentDir);
        }

        // 创建默认 SOUL.md
        Path soulFile = agentDir.resolve("SOUL.md");
        if (!Files.exists(soulFile)) {
            String soulContent = buildDefaultSoul(agent);
            Files.writeString(soulFile, soulContent);
        }
    }

    /**
     * 构建默认 SOUL.md 内容。
     */
    private String buildDefaultSoul(AgentDefinition agent) {
        return "# " + (agent.getName() != null ? agent.getName() : agent.getId()) + " - SOUL\n\n"
                + "## Who I Am\n\n"
                + (agent.getDescription() != null ? agent.getDescription() : "A helpful AI assistant.")
                + "\n\n## Vibe\n\n"
                + "Professional, helpful, and concise.\n\n"
                + "## System Prompt\n\n"
                + (agent.getSystemPrompt() != null ? agent.getSystemPrompt()
                        : "You are a helpful AI assistant. Complete tasks accurately and efficiently.")
                + "\n";
    }

    /**
     * 递归删除目录。
     */
    private void deleteDirectory(File directory) {
        File[] files = directory.listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.isDirectory()) {
                    deleteDirectory(file);
                } else {
                    file.delete();
                }
            }
        }
        directory.delete();
    }
}
