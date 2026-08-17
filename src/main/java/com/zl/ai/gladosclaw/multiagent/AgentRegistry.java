package com.zl.ai.gladosclaw.multiagent;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;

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
        AgentDefinition agent = cache.remove(agentId);
        if (agent == null) {
            return false;
        }

        // 删除 JSON 文件
        File jsonFile = getAgentFile(agentId);
        if (jsonFile.exists()) {
            Files.deleteIfExists(jsonFile.toPath());
        }

        // 删除智能体工作目录
        if (agent.getWorkspacePath() != null) {
            Path agentDir = Paths.get(agent.getWorkspacePath());
            if (Files.exists(agentDir)) {
                deleteDirectory(agentDir.toFile());
            }
        }

        logger.info("Agent deleted", Map.of("id", agentId, "name", agent.getName()));
        return true;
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
        return agentsDir.resolve(agentId + ".json").toFile();
    }

    private void save(AgentDefinition agent) throws IOException {
        if (!Files.exists(agentsDir)) {
            Files.createDirectories(agentsDir);
        }
        File file = getAgentFile(agent.getId());
        OBJECT_MAPPER.writeValue(file, agent);
    }

    private AgentDefinition loadFromFile(File file) throws IOException {
        return OBJECT_MAPPER.readValue(file, AgentDefinition.class);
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
