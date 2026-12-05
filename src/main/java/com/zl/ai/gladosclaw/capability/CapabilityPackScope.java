package com.zl.ai.gladosclaw.capability;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Immutable request-local pack snapshot. Nested installations restore the previous value. */
public final class CapabilityPackScope {
    private static final ThreadLocal<Snapshot> CURRENT = new ThreadLocal<>();

    private CapabilityPackScope() {}

    public record Entry(CapabilityPack.Loaded pack, Path resourceRoot, Map<String, Boolean> mcpConsents,
                        String learned) {
        public Entry(CapabilityPack.Loaded pack, Path resourceRoot) {
            this(pack, resourceRoot, Map.of(), "");
        }
        public Entry(CapabilityPack.Loaded pack, Path resourceRoot, Map<String, Boolean> mcpConsents) {
            this(pack, resourceRoot, mcpConsents, "");
        }
        public Entry {
            if (pack == null) throw new IllegalArgumentException("pack must not be null");
            resourceRoot = resourceRoot != null ? resourceRoot
                    : pack.root() != null ? pack.root() : pack.materialize(defaultCacheRoot());
            mcpConsents = mcpConsents == null ? Map.of() : Map.copyOf(mcpConsents);
            learned = learned == null ? "" : learned;
        }

        private static Path defaultCacheRoot() {
            return Path.of(System.getProperty("user.home"), ".glados", "packs", ".builtin");
        }
    }

    public record Snapshot(List<Entry> packs, boolean includeChecklist) {
        public Snapshot {
            packs = packs == null ? List.of() : List.copyOf(packs);
        }

        public static Snapshot empty() { return new Snapshot(List.of(), true); }

        public Snapshot withoutChecklist() { return new Snapshot(packs, false); }

        public List<CapabilityPack.Loaded> loadedPacks() {
            return packs.stream().map(Entry::pack).toList();
        }
    }

    public record Reclaim(Snapshot previous) implements AutoCloseable {
        @Override public void close() {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }

    public static Reclaim install(Snapshot snapshot) {
        Reclaim previous = new Reclaim(CURRENT.get());
        if (snapshot == null || snapshot.packs().isEmpty()) CURRENT.remove();
        else CURRENT.set(snapshot);
        return previous;
    }

    public static Snapshot current() {
        Snapshot current = CURRENT.get();
        return current == null ? Snapshot.empty() : current;
    }

    public static void clear() { CURRENT.remove(); }
}
