package com.zl.ai.gladosclaw.providers.media;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Runtime-owned registry; disabling an owner also removes its media adapters. */
public final class MediaAdapterPlugins {
    private record Entry(String owner, MediaAdapterPlugin adapter) {}
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    public void register(String owner, MediaAdapterPlugin adapter) {
        var pack = adapter.describe();
        MediaAdapterCatalog.validate(pack, false);
        MediaAdapterCatalog.require("plugin".equals(pack.getKind()) && owner.equals(pack.getPluginId()), "媒体插件必须声明自身 pluginId");
        MediaAdapterCatalog.require(!pack.getId().startsWith("builtin-"), "插件不可覆盖内置适配包");
        var prior = entries.putIfAbsent(pack.getId(), new Entry(owner, adapter));
        if (prior != null) throw new IllegalArgumentException("媒体适配器 id 已注册：" + pack.getId());
    }
    public void unregisterOwner(String owner) { entries.entrySet().removeIf(e -> e.getValue().owner().equals(owner)); }
    public List<MediaAdapterPack> list() { return entries.values().stream().map(e -> MediaAdapterCatalog.copy(e.adapter().describe(), MediaAdapterPack.class)).toList(); }
    public MediaAdapterPlugin require(MediaAdapterBinding binding) {
        var entry = entries.get(binding.getId());
        if (entry == null || !entry.owner().equals(binding.getSnapshot().getPluginId())) throw new IllegalArgumentException("媒体插件未启用或未安装：" + binding.getSnapshot().getPluginId());
        var current = entry.adapter().describe();
        if (!MediaAdapterCatalog.JSON.valueToTree(current).equals(MediaAdapterCatalog.JSON.valueToTree(binding.getSnapshot()))) throw new IllegalArgumentException("媒体插件版本与模型绑定版本不同，请重新绑定适配包");
        return entry.adapter();
    }
}
