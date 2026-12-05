package com.zl.ai.gladosclaw.team;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.zl.ai.gladosclaw.config.TeamConfig;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Persistent human ownership metadata for shared Web sessions. */
public final class TeamSessionStore {
    private final Path file;
    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private final Map<String, Ownership> ownership = new LinkedHashMap<>();

    public TeamSessionStore(String workspace) {
        this.file = Path.of(workspace, "team", "sessions.json");
        load();
    }

    public synchronized Ownership ensure(String sessionKey, String username) {
        if (sessionKey == null || sessionKey.isBlank() || username == null || username.isBlank()) return null;
        Ownership current = ownership.get(sessionKey);
        if (current == null) {
            current = new Ownership(sessionKey, username, username);
            ownership.put(sessionKey, current);
            save();
        }
        return current.copy();
    }

    /**
     * FR-TM-R03：新会话创建时把创建者的个人 Provider 账号 ID 固化到会话元数据。
     * 只有创建者本人可以固化；共享会话后续参与者不能让账号随当前用户漂移。
     */
    public synchronized void pinProviderAccount(String sessionKey, String username, TeamConfig config) {
        if (sessionKey == null || sessionKey.isBlank() || username == null || username.isBlank()) return;
        Ownership current = ownership.get(sessionKey);
        if (current == null || !username.equals(current.creator)) return;
        if (current.providerAccountId != null) return;
        if (config == null || config.getUser(username) == null) return;
        String account = config.getUser(username).getProviderAccountId();
        if (account != null && !account.isBlank()) {
            current.providerAccountId = account;
            current.updatedAt = Instant.now();
            save();
        }
    }

    /**
     * 移除会话归属记录。
     *
     * <p>用于创建流程的失败补偿：专家会话在绑定身份之前就要登记归属（否则存在
     * "已创建但未归属"的窗口，任何人抢先发消息就会成为所有者），绑定失败时必须
     * 把这次登记一并撤销，不能留下指向不存在会话的归属记录。</p>
     */
    public synchronized boolean remove(String sessionKey) {
        if (sessionKey == null || sessionKey.isBlank()) return false;
        if (ownership.remove(sessionKey) == null) return false;
        save();
        return true;
    }

    public synchronized Ownership get(String sessionKey) {
        Ownership current = ownership.get(sessionKey);
        return current == null ? null : current.copy();
    }

    public synchronized void recordPrompter(String sessionKey, String username) {
        Ownership current = ownership.get(sessionKey);
        if (current == null || username == null || username.isBlank()) return;
        if (!current.prompters.contains(username)) {
            current.prompters.add(username);
            current.updatedAt = Instant.now();
            save();
        }
    }

    public synchronized boolean assign(String sessionKey, String owner, String actor, TeamConfig config) {
        Ownership current = ownership.get(sessionKey);
        if (current == null || owner == null || owner.isBlank() || !canWrite(current, actor, config)) return false;
        current.owner = owner;
        current.updatedAt = Instant.now();
        save();
        return true;
    }

    public synchronized boolean canView(String sessionKey, String username, TeamConfig config) {
        if (!enabled(config)) return true;
        Ownership current = ownership.get(sessionKey);
        if (current == null || isOwner(current, username)) return true;
        String permission = rolePermission(username, config);
        return "view".equals(permission) || "write".equals(permission);
    }

    public synchronized boolean canWrite(String sessionKey, String username, TeamConfig config) {
        if (!enabled(config)) return true;
        Ownership current = ownership.get(sessionKey);
        return current == null || canWrite(current, username, config);
    }

    private boolean canWrite(Ownership current, String username, TeamConfig config) {
        if (isOwner(current, username)) return true;
        return "write".equals(rolePermission(username, config));
    }

    private boolean isOwner(Ownership current, String username) {
        return username != null && (username.equals(current.creator) || username.equals(current.owner));
    }

    private String rolePermission(String username, TeamConfig config) {
        TeamConfig.TeamRole role = config == null ? null : config.roleFor(username);
        String permission = role == null ? "none" : role.getSessionsOthers();
        return permission == null ? "none" : permission.toLowerCase();
    }

    private static boolean enabled(TeamConfig config) {
        return config != null && config.isEnabled() && config.getUsers() != null && !config.getUsers().isEmpty();
    }

    private void load() {
        try {
            if (!Files.exists(file)) return;
            List<Ownership> loaded = AtomicJsonStore.readJsonOrNull(file, mapper,
                    new TypeReference<List<Ownership>>() {});
            if (loaded != null) for (Ownership item : loaded) {
                if (item != null && item.sessionKey != null && !item.sessionKey.isBlank()) ownership.put(item.sessionKey, item);
            }
        } catch (RuntimeException ignored) {
            // Metadata failure must not make the normal session store unavailable.
        }
    }

    private void save() {
        try {
            AtomicJsonStore.write(file, mapper.writeValueAsString(new ArrayList<>(ownership.values())));
        } catch (Exception e) {
            throw new IllegalStateException("Unable to persist team session metadata", e);
        }
    }

    public static class Ownership {
        public String sessionKey;
        public String creator;
        public String owner;
        /** 创建时固化的个人 Provider 账号 ID（FR-TM-R03），共享会话不漂移。 */
        public String providerAccountId;
        public List<String> prompters = new ArrayList<>();
        public Instant createdAt = Instant.now();
        public Instant updatedAt = Instant.now();

        public Ownership() {}
        Ownership(String sessionKey, String creator, String owner) {
            this.sessionKey = sessionKey;
            this.creator = creator;
            this.owner = owner;
            this.prompters.add(creator);
        }
        Ownership copy() {
            Ownership copy = new Ownership();
            copy.sessionKey = sessionKey;
            copy.creator = creator;
            copy.owner = owner;
            copy.providerAccountId = providerAccountId;
            copy.prompters = prompters == null ? new ArrayList<>() : new ArrayList<>(prompters);
            copy.createdAt = createdAt;
            copy.updatedAt = updatedAt;
            return copy;
        }
    }
}
