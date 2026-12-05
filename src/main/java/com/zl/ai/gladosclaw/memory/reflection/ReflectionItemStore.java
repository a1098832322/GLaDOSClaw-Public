package com.zl.ai.gladosclaw.memory.reflection;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 反思候选存储（需求 §11.3）。
 *
 * <p>文件 {@code memory/dreaming/reflections.json}。与结构化记忆
 * （{@code MEMORIES.json}）分开存放：反思不会因为存在这里就参与上下文注入或
 * 晋升评估，用户确认时才由调用方显式写入记忆条目。</p>
 */
public final class ReflectionItemStore {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("memory.reflection");

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private static final int SCHEMA_VERSION = 1;
    /** 有界保留：反思是待复核队列，不是档案库。 */
    private static final int MAX_ITEMS = 500;

    /** 持久化文件外壳。 */
    public static class ReflectionFile {
        public List<ReflectionItem> items = new ArrayList<>();
    }

    /**
     * 按文件路径共享的监视器。
     *
     * <p>Web 层每个请求都会新建一个 store 实例，实例级 {@code synchronized} 在
     * "用户双击确认"这类并发下不起作用，会出现同一条反思被写入两条记忆条目。</p>
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, Object> LOCKS =
            new java.util.concurrent.ConcurrentHashMap<>();

    private final Path file;

    private Object lock() {
        return LOCKS.computeIfAbsent(file.toAbsolutePath().normalize().toString(), key -> new Object());
    }

    public ReflectionItemStore(String workspace) {
        Path root = Paths.get(workspace == null || workspace.isBlank() ? "." : workspace);
        this.file = root.resolve("memory").resolve("dreaming").resolve("reflections.json");
    }

    /** 全部反思候选，最新在前。 */
    public List<ReflectionItem> all() {
        List<ReflectionItem> items = load().items;
        List<ReflectionItem> sorted = new ArrayList<>(items);
        sorted.sort((a, b) -> {
            if (a.getCreatedAt() == null || b.getCreatedAt() == null) return 0;
            return b.getCreatedAt().compareTo(a.getCreatedAt());
        });
        return sorted;
    }

    /** 按状态过滤（null/空表示全部）。 */
    public List<ReflectionItem> byStatus(String status) {
        if (status == null || status.isBlank()) return all();
        String normalized = status.trim().toLowerCase(Locale.ROOT);
        return all().stream()
                .filter(item -> normalized.equals(String.valueOf(item.getStatus()).toLowerCase(Locale.ROOT)))
                .toList();
    }

    public ReflectionItem find(String id) {
        if (id == null || id.isBlank()) return null;
        return load().items.stream().filter(item -> id.equals(item.getId())).findFirst().orElse(null);
    }

    /**
     * 批量写入并去重（同一类型 + 同一正文只保留一条）。
     *
     * @return 实际新增的条数
     */
    public int addAll(List<ReflectionItem> additions) {
        if (additions == null || additions.isEmpty()) return 0;
        ReflectionFile payload = load();
        Set<String> known = new LinkedHashSet<>();
        payload.items.forEach(item -> known.add(item.dedupeKey()));
        int added = 0;
        for (ReflectionItem item : additions) {
            if (item == null || item.getContent() == null || item.getContent().isBlank()) continue;
            if (!known.add(item.dedupeKey())) continue;
            payload.items.add(item);
            added++;
        }
        if (added > 0) {
            trim(payload);
            save(payload);
            logger.info("Stored reflection candidates", Map.of("added", added));
        }
        return added;
    }

    /**
     * 原子地"认领"一条待复核反思：只有第一个调用者能把它从 pending 推进到 confirmed。
     *
     * <p>确认动作会写入一条长期记忆，重复执行会产生重复条目。认领成功才写入记忆，
     * 失败方看到的是"已被处理"，从而实现幂等（需求 §13.5 / §15.1）。</p>
     *
     * @return 认领成功时返回该条目；条目不存在、已被处理或参数非法时返回 {@code null}
     */
    public ReflectionItem claimForConfirm(String id) {
        if (id == null || id.isBlank()) return null;
        synchronized (lock()) {
            ReflectionFile payload = load();
            for (ReflectionItem item : payload.items) {
                if (!id.equals(item.getId())) continue;
                if (!ReflectionItem.STATUS_PENDING.equals(item.getStatus())) return null;
                item.setStatus(ReflectionItem.STATUS_CONFIRMED);
                save(payload);
                return item;
            }
            return null;
        }
    }

    /** 更新状态；返回是否找到并更新。 */
    public boolean setStatus(String id, String status, String promotedEntryId) {
        if (id == null || id.isBlank() || status == null || status.isBlank()) return false;
        synchronized (lock()) {
            ReflectionFile payload = load();
            for (ReflectionItem item : payload.items) {
                if (id.equals(item.getId())) {
                    item.setStatus(status);
                    if (promotedEntryId != null) item.setPromotedEntryId(promotedEntryId);
                    save(payload);
                    return true;
                }
            }
            return false;
        }
    }

    /** 各状态的计数（供页面显示待复核数量）。 */
    public Map<String, Integer> counts() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put(ReflectionItem.STATUS_PENDING, 0);
        counts.put(ReflectionItem.STATUS_CONFIRMED, 0);
        counts.put(ReflectionItem.STATUS_IGNORED, 0);
        for (ReflectionItem item : load().items) {
            String status = item.getStatus() == null
                    ? ReflectionItem.STATUS_PENDING : item.getStatus();
            counts.merge(status, 1, Integer::sum);
        }
        return counts;
    }

    /**
     * 超过上限时丢弃最旧的条目：先丢已处理（已确认/已忽略）的，再丢最旧的待复核项。
     *
     * <p>待复核项是用户可见的队列，能不丢就不丢；但队列必须有界，否则一个长期运行
     * 的工作空间会把反思文件堆到无法加载。丢弃会记日志，不静默。</p>
     */
    private void trim(ReflectionFile payload) {
        if (payload.items.size() <= MAX_ITEMS) return;
        int overflow = payload.items.size() - MAX_ITEMS;
        List<ReflectionItem> ordered = payload.items.stream()
                .sorted((a, b) -> {
                    boolean aPending = ReflectionItem.STATUS_PENDING.equals(a.getStatus());
                    boolean bPending = ReflectionItem.STATUS_PENDING.equals(b.getStatus());
                    if (aPending != bPending) return aPending ? 1 : -1;
                    if (a.getCreatedAt() == null || b.getCreatedAt() == null) return 0;
                    return a.getCreatedAt().compareTo(b.getCreatedAt());
                })
                .toList();
        Set<String> dropped = new LinkedHashSet<>();
        for (ReflectionItem item : ordered) {
            if (dropped.size() >= overflow) break;
            dropped.add(item.getId());
        }
        if (!dropped.isEmpty()) {
            payload.items.removeIf(item -> dropped.contains(item.getId()));
            logger.info("Trimmed reflection queue to its bound", Map.of(
                    "dropped", dropped.size(), "limit", MAX_ITEMS));
        }
    }

    private ReflectionFile load() {
        try {
            if (!Files.exists(file)) return new ReflectionFile();
            var read = AtomicJsonStore.readVersioned(file, MAPPER, SCHEMA_VERSION, ReflectionFile.class);
            ReflectionFile data = read.data();
            if (data == null) return new ReflectionFile();
            if (data.items == null) data.items = new ArrayList<>();
            return data;
        } catch (Exception e) {
            logger.warn("Failed to read reflection candidates; starting empty", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return new ReflectionFile();
        }
    }

    private void save(ReflectionFile payload) {
        try {
            Files.createDirectories(file.getParent());
            AtomicJsonStore.writeVersioned(file, MAPPER, SCHEMA_VERSION, payload);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to persist reflection candidates", e);
        }
    }
}
