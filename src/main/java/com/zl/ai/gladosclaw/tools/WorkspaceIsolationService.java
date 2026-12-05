package com.zl.ai.gladosclaw.tools;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.Base64;
import java.util.Properties;
import com.zl.ai.gladosclaw.runtime.CancellationToken;

/** Creates one immutable base snapshot/worktree per engineering attempt. */
final class WorkspaceIsolationService {
    private static final String ATTEMPT_METADATA = ".glados-attempt";
    private static final String BASELINE_METADATA = ".glados-baseline";
    private final Path workspaceRoot;
    private final Path isolationRoot;
    private final Map<String, Path> attempts = new ConcurrentHashMap<>();
    private final Map<String, String> baseCommits = new ConcurrentHashMap<>();
    private final Map<String, Map<String, String>> baseFiles = new ConcurrentHashMap<>();
    private final Map<String, Long> retainedUntil = new ConcurrentHashMap<>();
    private final Map<String, Long> leaseUntil = new ConcurrentHashMap<>();
    private final Map<String, String> states = new ConcurrentHashMap<>();
    private final int maxAttempts = Math.max(1,
            Integer.getInteger("glados.subagent.workspace.max-attempts", 128));
    private final Path auditPath;
    private final long retentionMs = Duration.ofDays(Math.max(1L,
            Long.getLong("glados.subagent.workspace.retention.days", 7L))).toMillis();
    private final long maxBytes = Math.max(0L,
            Long.getLong("glados.subagent.workspace.max-bytes", 10L * 1024L * 1024L * 1024L));
    private final long commandTimeoutMs = Math.max(1_000L,
            Long.getLong("glados.subagent.workspace.command-timeout-ms", 300_000L));

    WorkspaceIsolationService(String workspace) {
        this.workspaceRoot = Path.of(workspace).toAbsolutePath().normalize();
        this.isolationRoot = workspaceRoot.resolve(".subagent-worktrees").normalize();
        // Keep service diagnostics inside the already excluded registration root so
        // audit writes never turn the shared workspace dirty or alter its baseline.
        this.auditPath = isolationRoot.resolve(".glados-isolation-audit.jsonl");
        restoreRegistrations();
    }

    synchronized Path prepare(String taskId, int attempt) throws IOException {
        if (taskId == null || taskId.isBlank() || !taskId.matches("[A-Za-z0-9._-]{1,160}")) {
            throw new IOException("invalid isolated workspace task id");
        }
        cleanupExpired();
        Files.createDirectories(isolationRoot);
        if (maxBytes > 0 && directorySize(isolationRoot) >= maxBytes) {
            throw new IOException("isolated workspace capacity exhausted: byte limit reached");
        }
        try (var children = Files.list(isolationRoot)) {
            if (children.filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)).count() >= maxAttempts) {
                throw new IOException("isolated workspace capacity exhausted");
            }
        }
        Path target = isolationRoot.resolve(taskId + "-attempt-" + attempt).normalize();
        if (!target.startsWith(isolationRoot) || target.equals(workspaceRoot) || Files.exists(target)) {
            throw new IOException("invalid or existing isolated workspace path");
        }
        if (Files.exists(workspaceRoot.resolve(".git"))) {
            if (!git("status", "--porcelain", "--untracked-files=all", "--",
                    ".", ":(exclude).subagent-worktrees/**").isBlank()) {
                throw new IOException("shared workspace has uncommitted changes; explicit reviewed input is required");
            }
            String base = git("rev-parse", "HEAD").trim();
            git("worktree", "add", "--detach", target.toString(), base);
            baseCommits.put(taskId, base);
            writeAttemptMetadata(target, taskId, attempt, base, 0L, 0L, "PREPARED");
        } else {
            Files.createDirectories(target);
            Map<String, String> snapshot = snapshot(workspaceRoot);
            copySnapshot(workspaceRoot, target);
            baseFiles.put(taskId, snapshot);
            writeBaseline(target, snapshot);
            writeAttemptMetadata(target, taskId, attempt, "", 0L, 0L, "PREPARED");
        }
        attempts.put(taskId, target);
        states.put(taskId, "PREPARED");
        audit(taskId, "PREPARED", target);
        return target;
    }

    String diff(String taskId) throws IOException {
        Path target = registered(taskId);
        String base = baseCommits.get(taskId);
        if (base != null) return gitAt(target, "diff", "--binary", base, "--");
        Map<String, String> before = baseFiles.getOrDefault(taskId, Map.of());
        Map<String, String> after = snapshot(target);
        StringBuilder result = new StringBuilder();
        java.util.Set<String> paths = new java.util.TreeSet<>();
        paths.addAll(before.keySet());
        paths.addAll(after.keySet());
        for (String path : paths) {
            String oldHash = before.get(path);
            String newHash = after.get(path);
            if (oldHash == null) result.append("ADDED ").append(path).append('\n');
            else if (newHash == null) result.append("DELETED ").append(path).append('\n');
            else if (!oldHash.equals(newHash)) result.append("MODIFIED ").append(path).append('\n');
        }
        return result.toString();
    }

    boolean verify(String taskId, List<String> command, long timeoutMs) throws IOException {
        return verify(taskId, command, timeoutMs, null);
    }

    boolean verify(String taskId, List<String> command, long timeoutMs,
                   CancellationToken cancellationToken) throws IOException {
        Path target = registered(taskId);
        if ("RECOVERY_REQUIRED".equals(states.get(taskId))) {
            throw new IOException("workspace attempt requires explicit recovery before verification");
        }
        if (command == null || command.isEmpty()) throw new IllegalArgumentException("verification command is required");
        setState(taskId, "VERIFYING");
        long lease = System.currentTimeMillis() + Math.max(1_000L, timeoutMs <= 0 ? 300_000L : timeoutMs + 5_000L);
        leaseUntil.put(taskId, lease);
        writeAttemptMetadata(target, taskId, readAttemptNumber(target), baseCommits.get(taskId),
                retainedUntil.getOrDefault(taskId, 0L), lease, "VERIFYING");
        audit(taskId, "VERIFY_STARTED", target);
        Process process = new ProcessBuilder(command).directory(target.toFile()).redirectErrorStream(true).start();
        try {
            long deadline = timeoutMs <= 0 ? Long.MAX_VALUE
                    : System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            boolean finished = false;
            while (!finished) {
                if (cancellationToken != null && cancellationToken.isCancelled()) {
                    terminateProcessTree(process);
                    setState(taskId, "VERIFY_CANCELLED");
                    leaseUntil.remove(taskId);
                    audit(taskId, "VERIFY_CANCELLED", target);
                    return false;
                }
                long remainingNanos = deadline - System.nanoTime();
                if (remainingNanos <= 0) break;
                finished = process.waitFor(Math.max(1L, Math.min(100L,
                        TimeUnit.NANOSECONDS.toMillis(remainingNanos))), TimeUnit.MILLISECONDS);
            }
            if (!finished) {
                terminateProcessTree(process);
                setState(taskId, "VERIFY_FAILED");
                leaseUntil.remove(taskId);
                writeAttemptMetadata(target, taskId, readAttemptNumber(target), baseCommits.get(taskId),
                        retainedUntil.getOrDefault(taskId, 0L), 0L, "VERIFY_FAILED");
                audit(taskId, "VERIFY_TIMEOUT", target);
                return false;
            }
            boolean passed = process.exitValue() == 0;
            setState(taskId, passed ? "VERIFIED" : "VERIFY_FAILED");
            leaseUntil.remove(taskId);
            audit(taskId, passed ? "VERIFY_PASSED" : "VERIFY_FAILED", target);
            return passed;
        } catch (InterruptedException e) {
            terminateProcessTree(process);
            setState(taskId, "VERIFY_CANCELLED");
            leaseUntil.remove(taskId);
            audit(taskId, "VERIFY_CANCELLED", target);
            Thread.currentThread().interrupt();
            return false;
        }
    }

    synchronized void merge(String taskId, boolean authorized) throws IOException {
        if (!authorized) throw new IOException("merge authorization required");
        Path target = registered(taskId);
        if ("RECOVERY_REQUIRED".equals(states.get(taskId))) {
            throw new IOException("workspace attempt requires explicit recovery before merge");
        }
        leaseUntil.put(taskId, System.currentTimeMillis() + 300_000L);
        setState(taskId, "MERGING");
        audit(taskId, "MERGE_STARTED", target);
        String expectedBase = baseCommits.get(taskId);
        try {
            if (expectedBase == null) {
                mergeNonGit(taskId, target);
                setState(taskId, "MERGED");
                retainedUntil.remove(taskId);
                leaseUntil.remove(taskId);
                audit(taskId, "MERGED", target);
                return;
            }
            if (!expectedBase.equals(git("rev-parse", "HEAD").trim())) {
                throw new IOException("MERGE_CONFLICT: target branch moved");
            }
            if (!git("status", "--porcelain", "--untracked-files=all", "--",
                    ".", ":(exclude).subagent-worktrees/**").isBlank()) {
                throw new IOException("MERGE_CONFLICT: target workspace is dirty");
            }
            String patch = diff(taskId);
            if (patch.isBlank()) {
                setState(taskId, "MERGED");
                leaseUntil.remove(taskId);
                audit(taskId, "MERGED", target);
                return;
            }
            runGitWithInput(patch, "apply", "--whitespace=nowarn", "-");
            setState(taskId, "MERGED");
            leaseUntil.remove(taskId);
            audit(taskId, "MERGED", target);
        } catch (IOException e) {
            try {
                setState(taskId, e.getMessage() != null && e.getMessage().startsWith("MERGE_CONFLICT")
                        ? "CONFLICT" : "MERGE_FAILED");
            } catch (IOException ignored) { }
            throw e;
        }
    }

    /** Explicitly acknowledges a post-restart lease without touching shared files. */
    synchronized void recover(String taskId) throws IOException {
        Path target = registered(taskId);
        if (!"RECOVERY_REQUIRED".equals(states.get(taskId))) return;
        leaseUntil.remove(taskId);
        retainedUntil.put(taskId, System.currentTimeMillis() + retentionMs);
        states.put(taskId, "RETAINED");
        writeAttemptMetadata(target, taskId, readAttemptNumber(target), baseCommits.get(taskId),
                retainedUntil.get(taskId), 0L, "RETAINED");
        audit(taskId, "RECOVERED_RETAINED", target);
    }

    void cleanup(String taskId, boolean merged) throws IOException {
        Path target = attempts.get(taskId);
        String base = baseCommits.get(taskId);
        if (target == null || !target.startsWith(isolationRoot) || target.equals(workspaceRoot)) return;
        if (merged) {
            retainedUntil.remove(taskId);
            attempts.remove(taskId);
            baseCommits.remove(taskId);
            baseFiles.remove(taskId);
            states.remove(taskId);
            if (base != null) {
                git("worktree", "remove", "--force", target.toString());
            } else {
                deleteTree(target);
            }
        } else {
            long until = System.currentTimeMillis() + retentionMs;
            retainedUntil.put(taskId, until);
            states.put(taskId, "RETAINED");
            leaseUntil.remove(taskId);
            writeAttemptMetadata(target, taskId, readAttemptNumber(target), base == null ? "" : base,
                    until, 0L, "RETAINED");
            audit(taskId, "RETAINED", target);
        }
    }

    /** Removes only service-registered failed attempts whose retention period expired. */
    int cleanupExpired() throws IOException {
        long now = System.currentTimeMillis();
        int removed = 0;
        for (Map.Entry<String, Long> entry : new ArrayList<>(retainedUntil.entrySet())) {
            if (entry.getValue() > now) continue;
            String taskId = entry.getKey();
            Path matching = attempts.get(taskId);
            if (matching == null) matching = findRetainedPath(taskId);
            if (matching == null || !matching.startsWith(isolationRoot)
                    || !ownedAttempt(matching, taskId)) {
                retainedUntil.remove(taskId);
                continue;
            }
            String base = baseCommits.get(taskId);
            if (base != null) git("worktree", "remove", "--force", matching.toString());
            else deleteTree(matching);
            attempts.remove(taskId);
            baseCommits.remove(taskId);
            baseFiles.remove(taskId);
            states.remove(taskId);
            retainedUntil.remove(taskId);
            leaseUntil.remove(taskId);
            audit(taskId, "EXPIRED_CLEANUP", matching);
            removed++;
        }
        return removed;
    }

    private Path findRetainedPath(String taskId) throws IOException {
        if (!Files.isDirectory(isolationRoot)) return null;
        try (var paths = Files.list(isolationRoot)) {
            return paths.filter(path -> path.getFileName().toString().startsWith(taskId + "-attempt-"))
                    .filter(path -> ownedAttempt(path, taskId))
                    .findFirst().orElse(null);
        }
    }

    private static boolean ownedAttempt(Path target, String taskId) {
        if (target == null || Files.isSymbolicLink(target) || !Files.isDirectory(target)) return false;
        try {
            Properties metadata = readProperties(target.resolve(ATTEMPT_METADATA));
            return taskId.equals(metadata.getProperty("taskId"))
                    && Files.isRegularFile(target.resolve(ATTEMPT_METADATA), LinkOption.NOFOLLOW_LINKS);
        } catch (IOException ignored) {
            return false;
        }
    }

    private void mergeNonGit(String taskId, Path target) throws IOException {
        Map<String, String> before = baseFiles.get(taskId);
        if (before == null) throw new IOException("non-git attempt baseline is missing");
        Map<String, String> current = snapshot(workspaceRoot);
        if (!before.equals(current)) throw new IOException("MERGE_CONFLICT: non-git target changed since attempt creation");
        Map<String, String> after = snapshot(target);
        java.util.Set<String> paths = new java.util.TreeSet<>();
        paths.addAll(before.keySet());
        paths.addAll(after.keySet());
        for (String relative : paths) {
            Path destination = safeRelative(workspaceRoot, relative);
            Path source = safeRelative(target, relative);
            String oldHash = before.get(relative);
            String newHash = after.get(relative);
            if (newHash == null) {
                if (oldHash != null) Files.deleteIfExists(destination);
            } else if (!newHash.equals(oldHash)) {
                if (Files.isSymbolicLink(source) || Files.isSymbolicLink(destination)) {
                    throw new IOException("MERGE_CONFLICT: symbolic link is not mergeable: " + relative);
                }
                if (destination.getParent() != null) Files.createDirectories(destination.getParent());
                Files.copy(source, destination, StandardCopyOption.REPLACE_EXISTING,
                        LinkOption.NOFOLLOW_LINKS);
            }
        }
    }

    /**
     * 运行时控制面目录不参与隔离快照/复制/合并（R-NEW-03）：任何工作区根下的
     * {@code .subagent-worktrees/}（隔离注册根）、{@code state/}（SubagentManager 原子持久化）
     * 与 {@code sessions/}（子代理会话存储）都会在任务运行中被写入，遍历它们会与
     * {@code AtomicJsonStore} 的临时文件生命周期竞态（walk 到 {@code .subagents.json-*.tmp}
     * 后文件被删除，复制阶段抛 {@link java.nio.file.NoSuchFileException}）。
     */
    private static boolean excludedFromSnapshot(Path root, Path path) {
        return path.startsWith(root.resolve(".subagent-worktrees"))
                || path.startsWith(root.resolve("state"))
                || path.startsWith(root.resolve("sessions"));
    }

    private Map<String, String> snapshot(Path root) throws IOException {
        Map<String, String> result = new HashMap<>();
        if (!Files.isDirectory(root)) return result;
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (dir.equals(root)) return FileVisitResult.CONTINUE;
                // 进入目录前剪枝：运行时控制面目录整体跳过，遍历器与其临时文件无生命周期交集。
                return excludedFromSnapshot(root, dir)
                        ? FileVisitResult.SKIP_SUBTREE
                        : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
                if (Files.isSymbolicLink(path)) throw new IllegalStateException("symbolic link is not allowed: " + path);
                if (attrs.isRegularFile()) {
                    try {
                        result.put(root.relativize(path).toString(), hash(path));
                    } catch (NoSuchFileException vanished) {
                        // walk 与读取之间文件被删除（如运行时原子写入的临时文件）：不属于快照。
                    }
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                failOnSymbolicLink(file, exc);
                if (exc instanceof NoSuchFileException) return FileVisitResult.CONTINUE;
                throw new SnapshotException(exc);
            }
        });
        result.remove(ATTEMPT_METADATA);
        result.remove(BASELINE_METADATA);
        return result;
    }

    private void copySnapshot(Path sourceRoot, Path targetRoot) throws IOException {
        Files.walkFileTree(sourceRoot, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (dir.equals(sourceRoot)) return FileVisitResult.CONTINUE;
                if (excludedFromSnapshot(sourceRoot, dir)) return FileVisitResult.SKIP_SUBTREE;
                Files.createDirectories(targetRoot.resolve(sourceRoot.relativize(dir)));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
                if (Files.isSymbolicLink(path)) throw new IllegalStateException("symbolic link is not allowed: " + path);
                Path target = targetRoot.resolve(sourceRoot.relativize(path)).normalize();
                if (!target.startsWith(targetRoot)) throw new IllegalStateException("snapshot path escaped target");
                Files.createDirectories(target.getParent());
                try {
                    Files.copy(path, target, StandardCopyOption.COPY_ATTRIBUTES);
                } catch (NoSuchFileException vanished) {
                    // 复制间隙源文件被删除：跳过该文件，不使整个隔离准备失败。
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                failOnSymbolicLink(file, exc);
                if (exc instanceof NoSuchFileException) return FileVisitResult.CONTINUE;
                throw new SnapshotException(exc);
            }
        });
    }

    private static void failOnSymbolicLink(Path file, IOException exc) {
        // 悬空符号链接在读属性时表现为 NoSuchFileException：先按符号链接拒绝，再按消失文件跳过。
        if (Files.isSymbolicLink(file)) {
            throw new IllegalStateException("symbolic link is not allowed: " + file);
        }
    }

    private static Path safeRelative(Path root, String relative) throws IOException {
        if (relative == null || relative.isBlank()) throw new IOException("invalid snapshot path: " + relative);
        Path path = root.resolve(relative).normalize();
        if (!path.startsWith(root)) {
            throw new IOException("invalid snapshot path: " + relative);
        }
        return path;
    }

    private static String hash(Path path) throws IOException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path));
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte value : digest) result.append(String.format("%02x", value));
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IOException("SHA-256 is unavailable", impossible);
        }
    }

    private static final class SnapshotException extends RuntimeException {
        private final IOException cause;
        private SnapshotException(IOException cause) { super(cause); this.cause = cause; }
    }

    private Path registered(String taskId) throws IOException {
        Path target = attempts.get(taskId);
        if (target == null || !target.startsWith(isolationRoot) || target.equals(isolationRoot)
                || !ownedAttempt(target, taskId)) {
            throw new IOException("isolated workspace is not registered");
        }
        return target;
    }

    String status(String taskId) throws IOException {
        registered(taskId);
        return states.getOrDefault(taskId, "PREPARED");
    }

    private void setState(String taskId, String state) throws IOException {
        states.put(taskId, state);
        Path target = attempts.get(taskId);
        if (target != null && Files.isDirectory(target) && !Files.isSymbolicLink(target)) {
            writeAttemptMetadata(target, taskId, readAttemptNumber(target), baseCommits.get(taskId),
                    retainedUntil.getOrDefault(taskId, 0L), leaseUntil.getOrDefault(taskId, 0L), state);
        }
    }

    private static void terminateProcessTree(Process process) {
        ProcessHandle handle = process.toHandle();
        handle.descendants().sorted(Comparator.comparingLong(ProcessHandle::pid).reversed())
                .forEach(child -> { child.destroy(); if (child.isAlive()) child.destroyForcibly(); });
        process.destroy();
        if (process.isAlive()) process.destroyForcibly();
    }

    private void restoreRegistrations() {
        if (!Files.isDirectory(isolationRoot)) return;
        try (var paths = Files.list(isolationRoot)) {
            paths.filter(Files::isDirectory).forEach(target -> {
                try {
                    Properties metadata = readProperties(target.resolve(ATTEMPT_METADATA));
                    String taskId = metadata.getProperty("taskId", "");
                    if (taskId.isBlank() || !taskId.matches("[A-Za-z0-9._-]{1,160}")
                            || !target.normalize().startsWith(isolationRoot)
                            || Files.isSymbolicLink(target)
                            || !Files.isRegularFile(target.resolve(ATTEMPT_METADATA), LinkOption.NOFOLLOW_LINKS)) return;
                    String base = metadata.getProperty("baseCommit", "");
                    if (!base.isBlank()) baseCommits.put(taskId, base);
                    long until = parseLong(metadata.getProperty("retainedUntil"), 0L);
                    if (until > 0L) retainedUntil.put(taskId, until);
                    long lease = parseLong(metadata.getProperty("leaseUntil"), 0L);
                    if (lease > 0L) leaseUntil.put(taskId, lease);
                    if (base.isBlank()) {
                        Path baseline = target.resolve(BASELINE_METADATA);
                        if (!Files.isRegularFile(baseline)) return;
                        baseFiles.put(taskId, readBaseline(baseline));
                    }
                    String state = metadata.getProperty("state", until > 0L ? "RETAINED" : "PREPARED");
                    if ("VERIFYING".equals(state) || "MERGING".equals(state)) {
                        state = "RECOVERY_REQUIRED";
                        writeAttemptMetadata(target, taskId, (int) parseLong(metadata.getProperty("attempt"), 0L),
                                base, until, lease, state);
                        audit(taskId, "RECOVERY_REQUIRED", target);
                    }
                    // Adopt only after every required baseline/metadata check passed.
                    // A forged directory must remain an inert filesystem entry.
                    attempts.put(taskId, target.normalize());
                    states.put(taskId, state);
                } catch (IOException ignored) {
                    // An unregistered or corrupt directory is never adopted as an attempt.
                }
            });
        } catch (IOException ignored) {
            // The normal prepare path will report filesystem errors to the caller.
        }
    }

    private void writeAttemptMetadata(Path target, String taskId, int attempt,
                                      String baseCommit, long retainedUntilMs, long leaseUntilMs,
                                      String state) throws IOException {
        Properties metadata = new Properties();
        metadata.setProperty("taskId", taskId);
        metadata.setProperty("attempt", String.valueOf(attempt));
        metadata.setProperty("baseCommit", baseCommit == null ? "" : baseCommit);
        metadata.setProperty("retainedUntil", String.valueOf(Math.max(0L, retainedUntilMs)));
        metadata.setProperty("leaseUntil", String.valueOf(Math.max(0L, leaseUntilMs)));
        metadata.setProperty("state", state == null ? "PREPARED" : state);
        try (var output = Files.newOutputStream(target.resolve(ATTEMPT_METADATA))) {
            metadata.store(output, "GLaDOSClaw subagent workspace attempt");
        }
    }

    private void writeBaseline(Path target, Map<String, String> baseline) throws IOException {
        List<String> lines = new ArrayList<>();
        baseline.forEach((path, hash) -> lines.add(Base64.getUrlEncoder().withoutPadding()
                .encodeToString(path.getBytes(StandardCharsets.UTF_8)) + "\t" + hash));
        lines.sort(Comparator.naturalOrder());
        Files.write(target.resolve(BASELINE_METADATA), lines, StandardCharsets.UTF_8);
    }

    private static Properties readProperties(Path file) throws IOException {
        Properties properties = new Properties();
        try (var input = Files.newInputStream(file)) { properties.load(input); }
        return properties;
    }

    private static Map<String, String> readBaseline(Path file) throws IOException {
        Map<String, String> baseline = new HashMap<>();
        if (!Files.isRegularFile(file)) return baseline;
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            int separator = line.indexOf('\t');
            if (separator <= 0) continue;
            try {
                String path = new String(Base64.getUrlDecoder().decode(line.substring(0, separator)), StandardCharsets.UTF_8);
                String hash = line.substring(separator + 1);
                if (!path.isBlank() && !hash.isBlank()) baseline.put(path, hash);
            } catch (IllegalArgumentException ignored) { }
        }
        return baseline;
    }

    private static int readAttemptNumber(Path target) throws IOException {
        return (int) parseLong(readProperties(target.resolve(ATTEMPT_METADATA)).getProperty("attempt"), 0L);
    }

    private static long parseLong(String value, long fallback) {
        try { return Long.parseLong(value == null ? "" : value); }
        catch (NumberFormatException ignored) { return fallback; }
    }

    private void audit(String taskId, String event, Path target) {
        try {
            Path parent = auditPath.getParent();
            if (parent != null) Files.createDirectories(parent);
            String line = "{\"timestamp\":" + System.currentTimeMillis()
                    + ",\"taskId\":\"" + json(taskId) + "\",\"event\":\""
                    + json(event) + "\",\"path\":\"" + json(target == null ? "" : target.toString()) + "\"}\n";
            Files.writeString(auditPath, line, StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException ignored) {
            // Workspace cleanup remains recoverable even if diagnostics cannot be appended.
        }
    }

    private static String json(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\r", " ").replace("\n", " ");
    }

    private String gitAt(Path directory, String... args) throws IOException {
        String[] command = new String[args.length + 3];
        command[0] = "git"; command[1] = "-C"; command[2] = directory.toString();
        System.arraycopy(args, 0, command, 3, args.length);
        return runWithTimeout(command, commandTimeoutMs);
    }

    private static long directorySize(Path root) throws IOException {
        if (!Files.isDirectory(root)) return 0L;
        try (var paths = Files.walk(root)) {
            long total = 0L;
            for (Path path : paths.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).toList()) {
                try {
                    total = Math.addExact(total, Files.size(path));
                } catch (ArithmeticException overflow) {
                    return Long.MAX_VALUE;
                }
            }
            return total;
        }
    }

    private String runWithTimeout(String[] command, long timeoutMs) throws IOException {
        Process process = new ProcessBuilder(command).directory(workspaceRoot.toFile())
                .redirectErrorStream(true).start();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> {
            try {
                process.getInputStream().transferTo(output);
            } catch (IOException ignored) {
                // The process termination path owns the final error.
            }
        }, "isolated-git-output");
        reader.setDaemon(true);
        reader.start();
        try {
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                terminateProcessTree(process);
                reader.join(1_000L);
                throw new IOException("git command timed out after " + timeoutMs + "ms");
            }
            reader.join(1_000L);
            String text = output.toString(StandardCharsets.UTF_8);
            if (process.exitValue() != 0) throw new IOException("git command failed: " + text.trim());
            return text;
        } catch (InterruptedException e) {
            terminateProcessTree(process);
            Thread.currentThread().interrupt();
            throw new IOException("git command interrupted", e);
        }
    }

    private void runGitWithInput(String input, String... args) throws IOException {
        String[] command = new String[args.length + 1];
        command[0] = "git";
        System.arraycopy(args, 0, command, 1, args.length);
        Process process = new ProcessBuilder(command).directory(workspaceRoot.toFile()).redirectErrorStream(true).start();
        try (var output = process.getOutputStream()) {
            output.write(input.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        try {
            if (process.waitFor() != 0) {
                throw new IOException("git command failed: " + new String(process.getInputStream().readAllBytes()).trim());
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("git command interrupted", e);
        }
    }

    private String run(String... command) throws IOException {
        Process process = new ProcessBuilder(command).directory(workspaceRoot.toFile()).redirectErrorStream(true).start();
        try {
            String output = new String(process.getInputStream().readAllBytes());
            if (process.waitFor() != 0) throw new IOException("git command failed: " + output.trim());
            return output;
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("git command interrupted", e);
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); } catch (IOException e) { throw new RuntimeException(e); }
            });
        } catch (RuntimeException e) {
            if (e.getCause() instanceof IOException io) throw io;
            throw e;
        }
    }

    private String git(String... args) throws IOException {
        String[] command = new String[args.length + 1];
        command[0] = "git";
        System.arraycopy(args, 0, command, 1, args.length);
        Process process = new ProcessBuilder(command).directory(workspaceRoot.toFile())
                .redirectErrorStream(true).start();
        try {
            String output = new String(process.getInputStream().readAllBytes());
            if (process.waitFor() != 0) throw new IOException("git command failed: " + output.trim());
            return output;
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("git command interrupted", e);
        }
    }
}
