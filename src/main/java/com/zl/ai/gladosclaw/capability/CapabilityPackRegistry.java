package com.zl.ai.gladosclaw.capability;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/** Atomic, sorted view of builtin and local packs. */
public final class CapabilityPackRegistry {
    private record Snapshot(List<CapabilityPack.Loaded> packs, List<String> builtinIds,
                            List<CapabilityPackLoader.Warning> warnings) {}
    private final CapabilityPackLoader loader;
    private final PackValidator validator;
    private final AtomicReference<Snapshot> snapshot = new AtomicReference<>();

    public CapabilityPackRegistry(CapabilityPackLoader loader) {
        this(loader, new PackValidator());
    }

    public CapabilityPackRegistry(CapabilityPackLoader loader, PackValidator validator) {
        this.loader = loader;
        this.validator = validator;
        reload();
    }

    public synchronized void reload() {
        var result = loader.load(validator);
        snapshot.set(new Snapshot(result.packs(), result.builtinIds(), result.warnings()));
    }

    /** Local packs are re-read per turn; builtin content is immutable for the process. */
    public void reloadIfChanged() { reload(); }

    public List<CapabilityPack.Loaded> list() { return snapshot.get().packs(); }

    public Optional<CapabilityPack.Loaded> find(String id) {
        return list().stream().filter(pack -> pack.manifest().getId().equals(id)).findFirst();
    }

    public Set<String> builtinIds() { return Set.copyOf(snapshot.get().builtinIds()); }

    public List<CapabilityPackLoader.Warning> warnings() { return snapshot.get().warnings(); }
}
