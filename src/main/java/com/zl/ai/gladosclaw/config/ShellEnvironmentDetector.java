package com.zl.ai.gladosclaw.config;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Read-only, cached discovery. Discovery never installs or changes a runtime. */
public final class ShellEnvironmentDetector {
    public record Backend(String id, boolean available, String executable, String version,
                          String message, List<String> distros, String missingReason,
                          String defaultDistro, long probeDurationMs, Map<String, Integer> distroVersions) { }

    private static volatile List<Backend> cached;
    private static volatile long cachedAtNanos;
    private static final long CACHE_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(30);

    private ShellEnvironmentDetector() { }

    public static List<Backend> backends() {
        List<Backend> value = cached;
        if (value != null && System.nanoTime() - cachedAtNanos < CACHE_NANOS) return value;
        return discoverCached(false);
    }

    public static List<Backend> refresh() {
        return discoverCached(true);
    }

    private static List<Backend> discoverCached(boolean force) {
        synchronized (ShellEnvironmentDetector.class) {
            if (force || cached == null || System.nanoTime() - cachedAtNanos >= CACHE_NANOS) {
                try {
                    cached = discover();
                    cachedAtNanos = System.nanoTime();
                } catch (RuntimeException ignored) {
                    return List.of();
                }
            }
            return cached;
        }
    }

    private static List<Backend> discover() {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")) {
            boolean available = Files.isExecutable(Path.of("/bin/sh"));
            return List.of(new Backend("native-sh", available, "/bin/sh", "",
                    available ? "系统 shell" : "未找到系统 shell", List.of(),
                    available ? "" : "NOT_INSTALLED", "", 0, Map.of()));
        }
        Map<String, String> env = System.getenv();
        String root = env.getOrDefault("SystemRoot", "C:\\Windows");
        String ps = find(List.of(Path.of(root, "System32", "WindowsPowerShell", "v1.0", "powershell.exe")), "powershell.exe");
        List<Path> bashCandidates = new ArrayList<>();
        for (String key : List.of("ProgramFiles", "ProgramFiles(x86)", "LocalAppData")) {
            String dir = env.get(key);
            if (dir != null && !dir.isBlank()) bashCandidates.add(Path.of(dir, "Git", "bin", "bash.exe"));
        }
        String bash = findGitBash(bashCandidates);
        String wsl = find(List.of(Path.of(root, "System32", "wsl.exe")), "wsl.exe");
        var powershell = java.util.concurrent.CompletableFuture.supplyAsync(() ->
                probe("windows-powershell", ps, "-NoProfile", "-Command", "$PSVersionTable.PSVersion.ToString()"));
        var gitBash = java.util.concurrent.CompletableFuture.supplyAsync(() -> probe("git-bash", bash, "--version"));
        var wslResult = java.util.concurrent.CompletableFuture.supplyAsync(() -> probeWsl(wsl));
        return List.of(powershell.join(), gitBash.join(), wslResult.join());
    }

    private static String findGitBash(List<Path> candidates) {
        for (Path path : candidates) if (Files.isRegularFile(path)) return path.toAbsolutePath().toString();
        String path = System.getenv("PATH");
        if (path != null) for (String dir : path.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
            try {
                Path bin = Path.of(dir).toAbsolutePath().normalize();
                Path bash = bin.resolve("bash.exe");
                Path git = bin.getParent() == null ? bin.resolve("git.exe")
                        : bin.getParent().resolve("cmd").resolve("git.exe");
                if (Files.isRegularFile(bash) && (Files.isRegularFile(git) || Files.isRegularFile(bin.resolve("git.exe")))) {
                    return bash.toString();
                }
            } catch (RuntimeException ignored) { }
        }
        return "";
    }

    private static String find(List<Path> candidates, String name) {
        for (Path path : candidates) if (Files.isRegularFile(path)) return path.toAbsolutePath().toString();
        String path = System.getenv("PATH");
        if (path != null) for (String dir : path.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
            try {
                Path candidate = Path.of(dir, name);
                if (Files.isRegularFile(candidate)) return candidate.toAbsolutePath().toString();
            } catch (RuntimeException ignored) { }
        }
        return "";
    }

    private static Backend probe(String id, String executable, String... args) {
        if (executable.isBlank()) return new Backend(id, false, "", "", "未找到可执行文件",
                List.of(), "NOT_INSTALLED", "", 0, Map.of());
        RuntimeProbe.Result result = run(executable, args);
        boolean available = result.status() == RuntimeProbe.Status.SUCCESS;
        return new Backend(id, available, executable,
                available ? result.output().lines().findFirst().orElse("") : "",
                available ? "可用" : "检测失败或超时", List.of(), reason(result), "", result.durationMs(), Map.of());
    }

    private static Backend probeWsl(String executable) {
        return probeWsl(executable, command -> RuntimeProbe.run(command, 1200));
    }

    static Backend probeWsl(String executable, Function<List<String>, RuntimeProbe.Result> runner) {
        if (executable.isBlank()) return new Backend("wsl", false, "", "", "未找到 WSL",
                List.of(), "NOT_INSTALLED", "", 0, Map.of());
        RuntimeProbe.Result result = runner.apply(List.of(executable, "--list", "--quiet"));
        if (result.status() != RuntimeProbe.Status.SUCCESS) {
            return new Backend("wsl", false, executable, "", "无法检测 WSL 发行版",
                    List.of(), reason(result), "", result.durationMs(), Map.of());
        }
        List<String> distros = result.output().lines().map(String::trim).filter(s -> !s.isEmpty()).toList();
        String defaultDistro = "";
        Map<String, Integer> versions = new LinkedHashMap<>();
        long duration = result.durationMs();
        if (!distros.isEmpty()) {
            RuntimeProbe.Result verbose = runner.apply(List.of(executable, "--list", "--verbose"));
            duration += verbose.durationMs();
            if (verbose.status() == RuntimeProbe.Status.SUCCESS) {
                for (String line : verbose.output().lines().toList()) {
                    for (String distro : distros) {
                        var match = Pattern.compile("^\\s*(\\*)?\\s*" + Pattern.quote(distro)
                                + "\\s{2,}.*?\\s+([12])\\s*$").matcher(line);
                        if (match.matches()) {
                            versions.put(distro, Integer.parseInt(match.group(2)));
                            if (match.group(1) != null) defaultDistro = distro;
                            break;
                        }
                    }
                }
            }
        }
        return new Backend("wsl", !distros.isEmpty(), executable, "",
                distros.isEmpty() ? "WSL 已安装但没有发行版" : "可用", distros,
                distros.isEmpty() ? "NO_DISTRO" : "", defaultDistro, duration, Map.copyOf(versions));
    }

    private static String reason(RuntimeProbe.Result result) {
        return switch (result.status()) {
            case SUCCESS -> "";
            case TIMEOUT -> "TIMEOUT";
            case FAILED, UNAVAILABLE -> "PROBE_FAILED";
        };
    }

    private static RuntimeProbe.Result run(String executable, String... args) {
        List<String> command = new ArrayList<>();
        command.add(executable);
        command.addAll(List.of(args));
        return RuntimeProbe.run(command, 1200);
    }
}
