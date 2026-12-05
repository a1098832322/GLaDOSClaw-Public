package com.zl.ai.gladosclaw.execution;

import com.zl.ai.gladosclaw.config.RuntimeProbe;
import com.zl.ai.gladosclaw.config.ShellEnvironmentDetector;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Read-only Windows shell/WSL discovery. No installation or configuration is performed. */
public final class ExecutionEnvironmentDetector {
    private ExecutionEnvironmentDetector() { }

    public static ExecutionEnvironmentSnapshot detect(String workspace, boolean probeDistroCapabilities) {
        if (!isWindows()) return ExecutionEnvironmentSnapshot.nativeEnvironment(workspace);
        long started = System.nanoTime();
        String root = System.getenv().getOrDefault("SystemRoot", "C:\\Windows");
        String cmd = find(Path.of(root, "System32", "cmd.exe"), "cmd.exe");
        String powershell = find(Path.of(root, "System32", "WindowsPowerShell", "v1.0", "powershell.exe"), "powershell.exe");
        String pwsh = find(null, "pwsh.exe");
        ExecutionEnvironmentSnapshot.Shell cmdShell = shell("cmd", cmd, "", new String[]{"/d", "/c", "exit", "0"});
        ExecutionEnvironmentSnapshot.Shell psShell = shell("windows-powershell", powershell,
                "Desktop", new String[]{"-NoProfile", "-Command", "$PSVersionTable.PSVersion.ToString()"});
        ExecutionEnvironmentSnapshot.Shell pwshShell = shell("powershell", pwsh,
                "Core", new String[]{"-NoProfile", "-Command", "$PSVersionTable.PSVersion.ToString()"});

        ShellEnvironmentDetector.Backend detectedWsl = ShellEnvironmentDetector.backends().stream()
                .filter(item -> item != null && "wsl".equals(item.id())).findFirst().orElse(null);
        String wslExecutable = detectedWsl == null ? find(Path.of(root, "System32", "wsl.exe"), "wsl.exe")
                : detectedWsl.executable();
        String defaultDistro = detectedWsl == null ? "" : detectedWsl.defaultDistro();
        List<ExecutionEnvironmentSnapshot.Distro> distros = new ArrayList<>();
        if (detectedWsl != null) {
            for (String name : detectedWsl.distros()) {
                int version = detectedWsl.distroVersions().getOrDefault(name, 0);
                Map<String, Boolean> capabilities = probeDistroCapabilities && !wslExecutable.isBlank()
                        ? probeCapabilities(wslExecutable, name) : Map.of();
                distros.add(new ExecutionEnvironmentSnapshot.Distro(name, version,
                        name.equalsIgnoreCase(defaultDistro), true, false, capabilities));
            }
        }
        ExecutionEnvironmentSnapshot.Wsl wsl = detectedWsl == null
                ? ExecutionEnvironmentSnapshot.Wsl.unavailable("NOT_INSTALLED")
                : new ExecutionEnvironmentSnapshot.Wsl(detectedWsl.available(), wslExecutable, detectedWsl.version(),
                defaultDistro, detectedWsl.missingReason(), detectedWsl.probeDurationMs());
        boolean mappable = false;
        String mapped = "";
        String reason = "";
        if (wsl.available() && !defaultDistro.isBlank() && workspace != null && !workspace.isBlank()) {
            try {
                mapped = WslPathMapper.map(workspace, workspace, defaultDistro).mapped();
                mappable = true;
            } catch (ExecutionPlanException e) {
                reason = e.code();
            }
        } else if (wsl.available() && defaultDistro.isBlank()) {
            reason = "NO_DEFAULT_DISTRO";
        }
        String codePage = System.getProperty("sun.jnu.encoding", "");
        return new ExecutionEnvironmentSnapshot(System.getProperty("os.name", "Windows"),
                System.getProperty("os.arch", ""), System.getProperty("user.name", ""), codePage,
                cmdShell, psShell, pwshShell, wsl, distros, workspace, mapped, mappable, reason,
                "UTF-8", Instant.now());
    }

    private static ExecutionEnvironmentSnapshot.Shell shell(String id, String executable,
                                                             String edition, String[] probeArgs) {
        if (executable == null || executable.isBlank()) {
            return new ExecutionEnvironmentSnapshot.Shell(id, false, "", "", "", "NOT_INSTALLED", 0);
        }
        List<String> command = new ArrayList<>();
        command.add(executable);
        for (String arg : probeArgs) command.add(arg);
        RuntimeProbe.Result result = RuntimeProbe.run(command, 1200);
        String version = result.status() == RuntimeProbe.Status.SUCCESS
                ? result.output().lines().findFirst().orElse("") : "";
        String missing = switch (result.status()) {
            case SUCCESS -> "";
            case TIMEOUT -> "TIMEOUT";
            case FAILED, UNAVAILABLE -> "PROBE_FAILED";
        };
        return new ExecutionEnvironmentSnapshot.Shell(id, result.status() == RuntimeProbe.Status.SUCCESS,
                executable, version, edition, missing, result.durationMs());
    }

    private static Map<String, Boolean> probeCapabilities(String executable, String distro) {
        Map<String, Boolean> result = new LinkedHashMap<>();
        for (String capability : List.of("bash", "grep", "python", "node")) {
            RuntimeProbe.Result probe = RuntimeProbe.run(List.of(executable, "-d", distro, "--", "bash", "-lc",
                    "command -v " + capability), 1200);
            result.put(capability, probe.status() == RuntimeProbe.Status.SUCCESS && !probe.output().isBlank());
        }
        return Map.copyOf(result);
    }

    private static String find(Path preferred, String name) {
        if (preferred != null && Files.isRegularFile(preferred)) return preferred.toAbsolutePath().toString();
        String path = System.getenv("PATH");
        if (path == null) return "";
        for (String directory : path.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator))) {
            try {
                Path candidate = Path.of(directory, name);
                if (Files.isRegularFile(candidate)) return candidate.toAbsolutePath().toString();
            } catch (RuntimeException ignored) { }
        }
        return "";
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }
}
