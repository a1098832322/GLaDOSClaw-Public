package com.zl.ai.gladosclaw.hooks;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Hook 注册表：事件 → 该事件下所有 HookEntry 的有序列表。
 *
 * <p>由 {@link HookConfigLoader} 从 JSON 文件加载后构建；加载失败或无配置时返回一个空注册表。
 * 注册表不可变（构造后不允许再添加/移除条目），从而保证并发读取无需加锁。</p>
 */
public final class HookRegistry {

    /** 空注册表单例，当 hooks.json 不存在或加载失败时使用，保证主流程零开销。 */
    public static final HookRegistry EMPTY = new HookRegistry(new EnumMap<>(HookEvent.class));

    private volatile Map<HookEvent, List<HookEntry>> entries;
    private final Map<String, Map<HookEvent, List<HookEntry>>> ownedEntries = new java.util.HashMap<>();

    HookRegistry(Map<HookEvent, List<HookEntry>> entries) {
        Map<HookEvent, List<HookEntry>> copy = new EnumMap<>(HookEvent.class);
        for (Map.Entry<HookEvent, List<HookEntry>> e : entries.entrySet()) {
            copy.put(e.getKey(), Collections.unmodifiableList(new ArrayList<>(e.getValue())));
        }
        this.entries = Collections.unmodifiableMap(copy);
    }

    /**
     * 返回指定事件下所有配置的 HookEntry，未配置时返回空列表。
     */
    public List<HookEntry> getEntries(HookEvent event) {
        return entries.getOrDefault(event, Collections.emptyList());
    }

    /** 判断当前事件是否有任何 hook 配置，用于短路优化。 */
    public boolean hasEntries(HookEvent event) {
        List<HookEntry> list = entries.get(event);
        return list != null && !list.isEmpty();
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    public synchronized void registerOwner(String owner, Map<HookEvent, List<HookEntry>> hooks) {
        if (owner == null || owner.isBlank() || hooks == null || hooks.isEmpty()) return;
        unregisterOwner(owner);
        Map<HookEvent, List<HookEntry>> owned = new EnumMap<>(HookEvent.class);
        hooks.forEach((event, list) -> owned.put(event, List.copyOf(list)));
        ownedEntries.put(owner, owned);
        rebuild();
    }

    public synchronized void unregisterOwner(String owner) {
        if (owner != null && ownedEntries.remove(owner) != null) rebuild();
    }

    private void rebuild() {
        Map<HookEvent, List<HookEntry>> merged = new EnumMap<>(HookEvent.class);
        entries.forEach((event, list) -> merged.put(event, new ArrayList<>(list)));
        ownedEntries.values().forEach(byEvent -> byEvent.forEach((event, list) ->
                merged.computeIfAbsent(event, ignored -> new ArrayList<>()).addAll(list)));
        Map<HookEvent, List<HookEntry>> immutable = new EnumMap<>(HookEvent.class);
        merged.forEach((event, list) -> immutable.put(event, Collections.unmodifiableList(new ArrayList<>(list))));
        entries = Collections.unmodifiableMap(immutable);
    }
}
