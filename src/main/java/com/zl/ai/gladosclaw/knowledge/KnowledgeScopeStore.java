package com.zl.ai.gladosclaw.knowledge;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * "导入来源范围"的服务端登记表（§4.6）：{@code ~/.glados/knowledge/scopes-<fingerprint>.json}。
 *
 * <p>为什么来源范围必须由服务端发号：{@link DocumentIdentity#documentId} 把 {@code scopeId}
 * 拼进了文档标识。如果 scopeId 由浏览器自己编（例如"选中的文件夹路径"），换一台机器、
 * 换一个浏览器、或者用户重选一次同一个文件夹，就会算出不同的 documentId，同一份文件被
 * 重复导入成两篇文档。改由服务端在用户"选择来源"时发一个稳定的不透明 id，浏览器只负责
 * 回传，文档标识才跨会话稳定。</p>
 *
 * <p>持久化与 {@link KeywordIndexStore} 同构：按向量库指纹分区（切库后旧分区的范围不会被
 * 误用），整份文件重写，懒加载 + 双重检查锁，读失败降级为空表而不是抛异常——来源范围丢
 * 了最多是让用户重选一次来源，不该阻断整个知识库功能。</p>
 */
public class KnowledgeScopeStore {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("knowledge");
    /** 与 {@link KnowledgeBaseCatalog} 一致：容忍未知字段，保证回滚旧版本代码仍能读取新文件。 */
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private static final int SCHEMA_VERSION = 1;

    private static final String DEFAULT_SCOPE_NAME = "默认来源";
    private static final int MAX_SCOPE_NAME_LENGTH = 64;
    private static final int SCOPE_ID_RANDOM_LENGTH = 16;

    private final String fingerprint;
    private final Path file;
    private final Map<String, List<Scope>> scopesByKbId = new ConcurrentHashMap<>();
    private volatile boolean loaded = false;

    public KnowledgeScopeStore(String fingerprint) {
        this.fingerprint = fingerprint;
        this.file = Paths.get(System.getProperty("user.home"), ".glados", "knowledge",
                "scopes-" + fingerprint + ".json");
    }

    /** 登记表落盘路径；切库时用于把本地轨知识库的来源范围一并带过去。 */
    Path filePath() {
        return file;
    }

    /** 一个"导入来源"：服务端发放的不透明 id + 用户可读的名字 + 创建/最近使用时间。 */
    public record Scope(String scopeId, String name, long createdAt, long lastUsedAt) {
        public Scope() { this(null, null, 0L, 0L); }
    }

    /** 一个知识库下的全部来源范围（落盘结构，按 kbId 分组）。 */
    public record ScopeEntry(String kbId, List<Scope> scopes) {
        public ScopeEntry() { this(null, List.of()); }
    }

    /** 落盘文档顶层（schemaVersion 字段由 {@code AtomicJsonStore} 另行附加）。 */
    public record ScopeDocument(List<ScopeEntry> entries) {
        public ScopeDocument() { this(List.of()); }
    }

    /**
     * 列出某知识库的全部来源范围。
     *
     * @return 不可变副本；没有记录时返回空列表，绝不返回 {@code null}
     */
    public synchronized List<Scope> list(String kbId) {
        ensureLoaded();
        if (kbId == null) {
            return List.of();
        }
        List<Scope> scopes = scopesByKbId.get(kbId);
        return scopes == null || scopes.isEmpty() ? List.of() : List.copyOf(scopes);
    }

    /**
     * 新建一个来源范围。每次调用都发新的 scopeId——同名来源必须是两个不同的范围，
     * 否则"重新选一次文件夹"会被误判成同一个来源，把两批文档混在一起。
     */
    public synchronized Scope create(String kbId, String name) {
        if (kbId == null || kbId.isBlank()) {
            throw new IllegalArgumentException("知识库标识不能为空");
        }
        ensureLoaded();
        long now = System.currentTimeMillis();
        Scope scope = new Scope(newScopeId(), normalizeName(name), now, now);
        List<Scope> existing = scopesByKbId.get(kbId);
        List<Scope> updated = new ArrayList<>(existing == null ? List.of() : existing);
        updated.add(scope);
        scopesByKbId.put(kbId, List.copyOf(updated));
        persist();
        return scope;
    }

    /**
     * 取回某个来源范围，同时校验它确实属于该知识库（防止把 A 库的 scopeId 用到 B 库上）。
     *
     * @throws KnowledgeBaseException 缺失或跨库时抛 {@code scope_not_found}
     */
    public synchronized Scope require(String kbId, String scopeId) throws KnowledgeBaseException {
        ensureLoaded();
        if (kbId != null && scopeId != null) {
            List<Scope> scopes = scopesByKbId.get(kbId);
            if (scopes != null) {
                for (Scope scope : scopes) {
                    if (scopeId.equals(scope.scopeId())) {
                        return scope;
                    }
                }
            }
        }
        throw new KnowledgeBaseException("scope_not_found", "来源范围不存在或不属于该知识库", false);
    }

    /** 记录一次使用（更新 lastUsedAt 并落盘）；未知 scopeId 是 no-op，不产生多余写入。 */
    public synchronized void touch(String kbId, String scopeId) {
        ensureLoaded();
        if (kbId == null || scopeId == null) {
            return;
        }
        List<Scope> scopes = scopesByKbId.get(kbId);
        if (scopes == null || scopes.isEmpty()) {
            return;
        }
        List<Scope> updated = new ArrayList<>(scopes.size());
        boolean changed = false;
        long now = System.currentTimeMillis();
        for (Scope scope : scopes) {
            if (!changed && scopeId.equals(scope.scopeId())) {
                updated.add(new Scope(scope.scopeId(), scope.name(), scope.createdAt(), now));
                changed = true;
            } else {
                updated.add(scope);
            }
        }
        if (changed) {
            scopesByKbId.put(kbId, List.copyOf(updated));
            persist();
        }
    }

    /** 删除某知识库的全部来源范围（删库时调用）；没有记录时不落盘。 */
    public synchronized void removeBase(String kbId) {
        ensureLoaded();
        if (kbId != null && scopesByKbId.remove(kbId) != null) {
            persist();
        }
    }

    /** 懒加载：首次使用时读盘，之后全部走内存（与 {@link KnowledgeBaseCatalog} 同构）。 */
    private void ensureLoaded() {
        if (loaded) return;
        synchronized (this) {
            if (loaded) return;
            try {
                var versioned = AtomicJsonStore.readVersioned(file, MAPPER, SCHEMA_VERSION, ScopeDocument.class);
                if (versioned.data() != null && versioned.data().entries() != null) {
                    for (ScopeEntry entry : versioned.data().entries()) {
                        if (entry == null || entry.kbId() == null
                                || entry.scopes() == null || entry.scopes().isEmpty()) {
                            continue;
                        }
                        scopesByKbId.put(entry.kbId(), List.copyOf(entry.scopes()));
                    }
                }
            } catch (IOException e) {
                // 文件不存在是正常的首次使用场景；损坏也不阻断——等同于空登记表，
                // 用户重选一次来源即可，不该因此让整个知识库功能不可用。
                logger.warn("来源范围登记表读取失败，按空表继续", Map.of(
                        "fingerprint", fingerprint, "error", e.getMessage() == null ? "" : e.getMessage()));
            }
            loaded = true;
        }
    }

    private void persist() {
        try {
            List<ScopeEntry> entries = new ArrayList<>(scopesByKbId.size());
            for (Map.Entry<String, List<Scope>> entry : scopesByKbId.entrySet()) {
                entries.add(new ScopeEntry(entry.getKey(), List.copyOf(entry.getValue())));
            }
            AtomicJsonStore.writeVersioned(file, MAPPER, SCHEMA_VERSION, new ScopeDocument(entries));
        } catch (IOException e) {
            logger.error("来源范围登记表写盘失败", Map.of(
                    "fingerprint", fingerprint, "error", e.getMessage() == null ? "" : e.getMessage()));
        }
    }

    /** 名字缺省为"默认来源"；trim 后超过 64 字符截断——落盘文件不该被一个超长名字撑爆。 */
    private static String normalizeName(String name) {
        if (name == null || name.isBlank()) {
            return DEFAULT_SCOPE_NAME;
        }
        String trimmed = name.trim();
        return trimmed.length() > MAX_SCOPE_NAME_LENGTH
                ? trimmed.substring(0, MAX_SCOPE_NAME_LENGTH)
                : trimmed;
    }

    private static String newScopeId() {
        return "sc_" + UUID.randomUUID().toString().replace("-", "").substring(0, SCOPE_ID_RANDOM_LENGTH);
    }
}
