package com.zl.ai.gladosclaw.tools;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Bounded, content-free snapshots; changes are observations, not proof of attribution. */
public final class WorkspaceDeletionTracker {
    private static final int MAX_ENTRIES = 30000;
    private static final int MAX_DELETIONS = 200;
    private static final long MAX_SCAN_NANOS = 2_000_000_000L;
    private final Path root;
    private final Snapshot before;

    public record Result(List<String> deletedPaths, boolean incomplete) { }
    private record Snapshot(Set<String> paths, boolean incomplete) { }

    private WorkspaceDeletionTracker(Path root) {
        this.root = root;
        this.before = scan(root);
    }

    public static WorkspaceDeletionTracker start(String workspace) {
        Path root = null;
        try { if (workspace != null && !workspace.isBlank()) root = Path.of(workspace).toAbsolutePath().normalize(); }
        catch (RuntimeException ignored) { }
        return new WorkspaceDeletionTracker(root);
    }

    public Result finish() {
        Snapshot after = scan(root);
        if (before.incomplete || after.incomplete) return new Result(List.of(), true);
        List<String> deleted = new ArrayList<>();
        boolean truncated = false;
        for (String path : before.paths) {
            if (!after.paths.contains(path)) {
                if (deleted.size() == MAX_DELETIONS) { truncated = true; break; }
                deleted.add(path);
            }
        }
        return new Result(List.copyOf(deleted), truncated);
    }

    private static Snapshot scan(Path root) {
        Set<String> paths = new LinkedHashSet<>();
        boolean[] incomplete = { false };
        long deadline = System.nanoTime() + MAX_SCAN_NANOS;
        try {
            if (root == null || Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS))
                return new Snapshot(paths, true);
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                private FileVisitResult check() {
                    if (paths.size() >= MAX_ENTRIES || System.nanoTime() >= deadline) {
                        incomplete[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (check() == FileVisitResult.TERMINATE) return FileVisitResult.TERMINATE;
                    if (!dir.equals(root)) paths.add(root.relativize(dir).toString() + "/");
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (check() == FileVisitResult.TERMINATE) return FileVisitResult.TERMINATE;
                    paths.add(root.relativize(file).toString());
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    incomplete[0] = true;
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException | RuntimeException e) { incomplete[0] = true; }
        return new Snapshot(paths, incomplete[0]);
    }
}
