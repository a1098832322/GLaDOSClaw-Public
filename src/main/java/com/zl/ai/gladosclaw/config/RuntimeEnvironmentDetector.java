package com.zl.ai.gladosclaw.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.security.SandboxMode;
import com.zl.ai.gladosclaw.security.SystemProcessSandboxProvider;

/**
 * Detects runtimes available to the Java process.
 *
 * <p>The detector is deliberately non-persistent.  It only fills an empty
 * configuration value so a manually configured path is never replaced by a
 * value discovered from the launch environment.</p>
 */
public final class RuntimeEnvironmentDetector {
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("runtime.environment");

    private RuntimeEnvironmentDetector() {
    }

    /** Fill empty Node.js/Python settings from the process environment. */
    public static void apply(AgentConfig agentConfig) {
        if (agentConfig == null) {
            return;
        }
        Map<String, String> environment = System.getenv();
        String osName = System.getProperty("os.name", "");
        if (agentConfig.getNodeExecutablePath().isBlank()) {
            detectNode(environment, osName).ifPresent(agentConfig::setNodeExecutablePath);
        }
        if (agentConfig.getPythonExecutablePath().isBlank()) {
            detectPython(environment, osName).ifPresent(agentConfig::setPythonExecutablePath);
        }
        if (agentConfig.getSecurity().isRestricted()) {
            SystemProcessSandboxProvider sandbox = new SystemProcessSandboxProvider();
            if (!sandbox.isAvailable(SandboxMode.READ_ONLY)) {
                logger.warn("Restricted workspace mode has no system process sandbox; exec will be denied",
                        Map.of("os", osName, "hint", "install bwrap/sandbox-exec or keep exec disabled"));
            }
        }
    }

    /** Human-readable diagnostic used by configuration and environment tests. */
    public static String processSandboxDiagnostic() {
        String osName = System.getProperty("os.name", "");
        SystemProcessSandboxProvider sandbox = new SystemProcessSandboxProvider();
        com.zl.ai.gladosclaw.security.SandboxCapabilities caps = sandbox.capabilities(SandboxMode.WORKSPACE_WRITE);
        if (caps.anyConfinement()) {
            return "系统级进程沙箱可用（" + caps.describe() + "）";
        }
        // R-S2 诚实性：不存在"应用级拦截"回退路径，受限 exec 的实际行为是被拒绝。
        return "警告：" + osName + " 上系统级进程沙箱（sandbox）不可用；受限 exec 将被拒绝执行。"
                + " 可安装 bwrap（Linux）/ 使用 macOS 内置 seatbelt / 在 Windows 上启用受限令牌后端。";
    }

    static Optional<String> detectNode(Map<String, String> environment, String osName) {
        String[] explicit = {"NODE", "NODE_BINARY", "NODE_HOME", "NVM_BIN"};
        String[] executables = executableNames("node", osName);
        return detect(environment, explicit, executables, osName);
    }

    static Optional<String> detectPython(Map<String, String> environment, String osName) {
        String[] explicit = {"PYTHON", "PYTHON3", "PYTHON_EXECUTABLE", "PYTHON_HOME", "VIRTUAL_ENV", "CONDA_PREFIX"};
        String[] executables = executableNames("python3", osName, "python");
        return detect(environment, explicit, executables, osName);
    }

    /** Find a runtime using the launch environment without changing saved configuration. */
    public static Optional<String> detectRuntime(String runtime) {
        String osName = System.getProperty("os.name", "");
        return "node".equals(runtime) ? detectNode(System.getenv(), osName)
                : "python".equals(runtime) ? detectPython(System.getenv(), osName) : Optional.empty();
    }

    private static Optional<String> detect(Map<String, String> environment,
                                           String[] explicitVariables,
                                           String[] executables,
                                           String osName) {
        for (String variable : explicitVariables) {
            String value = environment.get(variable);
            if (value == null || value.isBlank()) {
                continue;
            }
            String resolved = resolveConfiguredExecutable(value, executables, osName);
            if (resolved != null) {
                return Optional.of(resolved);
            }
            // A bare command can still be valid when the environment map uses
            // a shell-specific PATH representation.
            if (!looksLikePath(value) && commandOnPath(value, environment.get("PATH"), osName)) {
                return Optional.of(value.trim());
            }
        }

        String path = environment.get("PATH");
        if (path == null || path.isBlank()) {
            return Optional.empty();
        }
        for (String directory : path.split(java.util.regex.Pattern.quote(pathSeparator(osName)))) {
            if (directory == null || directory.isBlank()) {
                continue;
            }
            for (String executable : executables) {
                Path candidate = expandHome(directory.trim()).resolve(executable);
                if (isExecutable(candidate, osName)) {
                    return Optional.of(candidate.toAbsolutePath().normalize().toString());
                }
            }
        }
        return Optional.empty();
    }

    /** Resolve a configured executable or a directory containing one. */
    public static String resolveConfiguredExecutable(String configured, String... executableNames) {
        return resolveConfiguredExecutable(configured, executableNames, System.getProperty("os.name", ""));
    }

    private static String resolveConfiguredExecutable(String configured, String[] executableNames, String osName) {
        if (configured == null || configured.isBlank()) {
            return null;
        }
        String value = configured.trim();
        Path path;
        try {
            path = expandHome(value);
        } catch (RuntimeException e) {
            return null;
        }
        if (Files.isDirectory(path)) {
            for (Path directory : new Path[]{path, path.resolve("bin"), path.resolve("Scripts")}) {
                for (String executable : executableNames) {
                    String name = osName.toLowerCase(Locale.ROOT).contains("win")
                            && !executable.toLowerCase(Locale.ROOT).endsWith(".exe")
                            ? executable + ".exe" : executable;
                    Path candidate = directory.resolve(name);
                    if (isExecutable(candidate, osName)) {
                        return candidate.toAbsolutePath().normalize().toString();
                    }
                }
            }
            return null;
        }
        if (isExecutable(path, osName)) {
            return path.toAbsolutePath().normalize().toString();
        }
        return null;
    }

    private static boolean commandOnPath(String command, String pathValue, String osName) {
        if (pathValue == null || pathValue.isBlank()) {
            return false;
        }
        for (String directory : pathValue.split(java.util.regex.Pattern.quote(pathSeparator(osName)))) {
            if (directory.isBlank()) continue;
            if (isExecutable(expandHome(directory.trim()).resolve(command), osName)) return true;
        }
        return false;
    }

    private static String[] executableNames(String primary, String osName, String... alternates) {
        boolean windows = osName != null && osName.toLowerCase(Locale.ROOT).contains("win");
        String[] names = new String[1 + alternates.length];
        names[0] = windows ? primary + ".exe" : primary;
        for (int i = 0; i < alternates.length; i++) {
            names[i + 1] = windows ? alternates[i] + ".exe" : alternates[i];
        }
        return names;
    }

    private static boolean looksLikePath(String value) {
        return value.contains("/") || value.contains("\\") || value.startsWith("~")
                || (value.length() > 1 && value.charAt(1) == ':');
    }

    private static String pathSeparator(String osName) {
        return osName != null && osName.toLowerCase(Locale.ROOT).contains("win")
                ? ";" : java.io.File.pathSeparator;
    }

    private static boolean isExecutable(Path path, String osName) {
        return Files.isRegularFile(path)
                && (Files.isExecutable(path) || (osName != null && osName.toLowerCase(Locale.ROOT).contains("win")));
    }

    private static Path expandHome(String value) {
        return PathResolver.expandHomePath(value);
    }
}
