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
import java.util.stream.Collectors;

/**
 * 团队注册中心
 * <p>
 * 管理持久化团队定义的 CRUD 操作。
 * 团队数据以 JSON 文件形式存储在 {@code <workspace>/teams/} 目录下。
 * 使用 ConcurrentHashMap 作为内存缓存，保证线程安全。
 * </p>
 */
public class TeamRegistry {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("multiagent");

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    /** 团队 JSON 文件存储目录 */
    private final Path teamsDir;

    /** 关联的智能体注册中心（用于验证成员存在性） */
    private final AgentRegistry agentRegistry;

    /** 内存缓存：teamId -> TeamDefinition */
    private final ConcurrentHashMap<String, TeamDefinition> cache = new ConcurrentHashMap<>();

    /**
     * 构造注册中心。
     *
     * @param workspacePath 工作空间根路径
     * @param agentRegistry 智能体注册中心（用于验证成员）
     */
    public TeamRegistry(String workspacePath, AgentRegistry agentRegistry) {
        this.teamsDir = Paths.get(workspacePath, "teams");
        this.agentRegistry = agentRegistry;
    }

    /**
     * 从磁盘扫描并加载所有团队定义到缓存。
     *
     * @return 加载的团队数量
     */
    public int initialize() {
        cache.clear();
        if (!Files.exists(teamsDir)) {
            return 0;
        }

        File[] files = teamsDir.toFile().listFiles((d, name) ->
                name.endsWith(".json") && !name.endsWith("-history.json"));
        if (files == null || files.length == 0) {
            return 0;
        }

        int count = 0;
        for (File file : files) {
            try {
                TeamDefinition team = loadFromFile(file);
                // Do not admit an on-disk record whose id cannot be used by
                // the plan store and HTTP path boundary. One bad legacy file
                // must not make GET /api/teams return 400 for every team.
                if (team != null && team.getId() != null) {
                    validateTeamId(team.getId());
                    cache.put(team.getId(), team);
                    count++;
                }
            } catch (IOException | IllegalArgumentException e) {
                logger.warn("Failed to load team definition", Map.of("file", file.getName(), "error", e.getMessage()));
            }
        }

        logger.info("Team registry initialized", Map.of("count", count, "dir", teamsDir.toString()));
        return count;
    }

    /**
     * 注册新团队。
     *
     * @param team 团队定义
     * @throws IllegalArgumentException 如果 ID 已存在或成员无效
     * @throws IOException              如果保存失败
     */
    public TeamDefinition create(TeamDefinition team) throws IOException {
        if (team.getId() == null || team.getId().isBlank()) {
            throw new IllegalArgumentException("Team ID is required");
        }
        validateTeamId(team.getId());
        if (cache.containsKey(team.getId())) {
            throw new IllegalArgumentException("Team already exists: " + team.getId());
        }

        // 验证成员存在
        validateMembers(team);

        team.setCreatedAt(System.currentTimeMillis());
        team.setUpdatedAt(System.currentTimeMillis());

        save(team);
        cache.put(team.getId(), team);
        logger.info("Team created", Map.of("id", team.getId(), "name", team.getName(), "members", team.getMemberCount()));
        return team;
    }

    /**
     * 更新已有团队。
     *
     * @param team 团队定义
     * @throws IllegalArgumentException 如果 ID 不存在或成员无效
     * @throws IOException              如果保存失败
     */
    public TeamDefinition update(TeamDefinition team) throws IOException {
        if (team.getId() == null || !cache.containsKey(team.getId())) {
            throw new IllegalArgumentException("Team not found: " + team.getId());
        }
        validateTeamId(team.getId());

        // 验证成员存在
        validateMembers(team);

        team.setUpdatedAt(System.currentTimeMillis());
        save(team);
        cache.put(team.getId(), team);
        logger.info("Team updated", Map.of("id", team.getId(), "name", team.getName(), "members", team.getMemberCount()));
        return team;
    }

    /**
     * 删除团队。
     *
     * @param teamId 团队 ID
     * @return 是否成功删除
     */
    public boolean delete(String teamId) throws IOException {
        validateTeamId(teamId);
        TeamDefinition team = cache.remove(teamId);
        if (team == null) {
            return false;
        }

        File jsonFile = getTeamFile(teamId);
        if (jsonFile.exists()) {
            Files.deleteIfExists(jsonFile.toPath());
        }

        logger.info("Team deleted", Map.of("id", teamId, "name", team.getName()));
        return true;
    }

    /**
     * 根据 ID 获取团队。
     */
    public TeamDefinition get(String teamId) {
        return cache.get(teamId);
    }

    /**
     * 列出所有已注册的团队（按名称排序）。
     */
    public List<TeamDefinition> listAll() {
        List<TeamDefinition> list = new ArrayList<>(cache.values());
        list.sort(Comparator.comparing(t -> t.getName() != null ? t.getName() : ""));
        return list;
    }

    /**
     * 检查团队是否存在。
     */
    public boolean exists(String teamId) {
        return cache.containsKey(teamId);
    }

    /**
     * 获取已注册团队数量。
     */
    public int count() {
        return cache.size();
    }

    /**
     * 获取指定智能体所属的所有团队。
     *
     * @param agentId 智能体 ID
     * @return 包含该智能体的团队列表
     */
    public List<TeamDefinition> getTeamsForAgent(String agentId) {
        return cache.values().stream()
                .filter(t -> t.hasMember(agentId))
                .collect(Collectors.toList());
    }

    /**
     * 获取团队成员的智能体定义列表。
     *
     * @param teamId 团队 ID
     * @return 成员智能体定义列表
     */
    public List<AgentDefinition> getMembers(String teamId) {
        TeamDefinition team = cache.get(teamId);
        if (team == null || team.getMemberIds() == null) {
            return List.of();
        }
        return team.getMemberIds().stream()
                .map(agentRegistry::get)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
    }

    /**
     * 获取存储目录路径。
     */
    public String getTeamsDir() {
        return teamsDir.toString();
    }

    // -------------------------------------------------------------------------
    // Private helpers
    // -------------------------------------------------------------------------

    private File getTeamFile(String teamId) {
        validateTeamId(teamId);
        return teamsDir.resolve(teamId + ".json").toFile();
    }

    private static void validateTeamId(String teamId) {
        if (!WebUtils.isValidIdentifier(teamId)) {
            throw new IllegalArgumentException("Invalid team ID");
        }
    }

    private void save(TeamDefinition team) throws IOException {
        if (!Files.exists(teamsDir)) {
            Files.createDirectories(teamsDir);
        }
        File file = getTeamFile(team.getId());
        // P1-PERSIST-02：原子写入（临时文件 + fsync + 原子替换 + .bak 备份）
        String json = OBJECT_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(team);
        com.zl.ai.gladosclaw.util.AtomicJsonStore.write(file.toPath(), json);
    }

    private TeamDefinition loadFromFile(File file) throws IOException {
        // P1-PERSIST-02：主文件损坏时回退 .bak 备份
        TeamDefinition team = com.zl.ai.gladosclaw.util.AtomicJsonStore.readJsonOrNull(
                file.toPath(), OBJECT_MAPPER, TeamDefinition.class);
        if (team == null) {
            throw new IOException("Team file unreadable: " + file.getName());
        }
        return team;
    }

    /**
     * 验证团队成员是否都是已注册的智能体。
     */
    private void validateMembers(TeamDefinition team) {
        if (team.getMemberIds() == null || team.getMemberIds().isEmpty()) {
            return; // 允许空团队
        }
        for (String memberId : team.getMemberIds()) {
            if (!agentRegistry.exists(memberId)) {
                logger.warn("Team member not found in agent registry", Map.of("teamId", team.getId(), "memberId", memberId));
            }
        }
        // 验证队长
        if (team.getLeaderId() != null && !team.getLeaderId().isBlank()) {
            if (!team.hasMember(team.getLeaderId())) {
                logger.warn("Team leader is not a member", Map.of("teamId", team.getId(), "leaderId", team.getLeaderId()));
            }
        }
    }
}
