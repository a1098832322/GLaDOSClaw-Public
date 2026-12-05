package com.zl.ai.gladosclaw.execution;

import java.util.Locale;
import java.util.regex.Pattern;

/** Deterministic Windows command router. It never retries a failed backend. */
public final class ExecutionRouter {
    private static final Pattern POSIX_WORD = Pattern.compile("(?i)(^|[^A-Za-z0-9_])(ls|grep|sed|awk|find|xargs|chmod|chown|bash|sh|python3|which)(\\s|$)");
    private static final Pattern WINDOWS_WORD = Pattern.compile("(?i)(^|[^A-Za-z0-9_])(get-childitem|get-content|set-content|get-process|get-service|powershell|pwsh)(\\s|$)");

    private ExecutionRouter() { }

    public static ExecutionRoute route(String command, ExecBackend requested, ExecBackend configured,
                                       ExecutionEnvironmentSnapshot environment) {
        return route(command, requested, configured, "", environment);
    }

    public static ExecutionRoute route(String command, ExecBackend requested, ExecBackend configured,
                                       String configuredDistro, ExecutionEnvironmentSnapshot environment) {
        ExecBackend ask = requested == null || requested == ExecBackend.AUTO ? configured : requested;
        if (ask == null) ask = ExecBackend.AUTO;
        String requestedValue = (requested == null ? ExecBackend.AUTO : requested).wireValue();
        if (!environment.windows()) {
            return new ExecutionRoute(requestedValue, ExecBackend.CMD, "", "NATIVE_PLATFORM", "HIGH", false, "");
        }
        if (ask == ExecBackend.WSL) return wsl(requestedValue, configuredDistro, environment);
        if (ask == ExecBackend.POWERSHELL) return powershell(requestedValue, environment);
        if (ask == ExecBackend.CMD) return cmd(requestedValue, environment);

        String value = command == null ? "" : command.trim();
        if (isPosix(value)) {
            ExecutionEnvironmentSnapshot.Distro distro = configuredDistro == null || configuredDistro.isBlank()
                    ? environment.defaultDistro() : environment.distro(configuredDistro);
            if (!configuredDistro.isBlank() && distro == null) {
                return error(requestedValue, "DISTRO_UNAVAILABLE");
            }
            if (environment.wsl().available() && distro != null) {
                return new ExecutionRoute(requestedValue, ExecBackend.WSL,
                        distro.name(), "POSIX_COMMAND_WITH_WSL_AVAILABLE", "HIGH", false, "");
            }
            return new ExecutionRoute(requestedValue, null, "", "POSIX_COMMAND_REQUIRES_WSL", "HIGH", true, "WSL_REQUIRED");
        }
        if (isWindows(value) || !isSimpleWindowsCommand(value)) {
            if (environment.powershellAvailable()) {
                return new ExecutionRoute(requestedValue, ExecBackend.POWERSHELL, "",
                        isWindows(value) ? "WINDOWS_NATIVE_COMMAND" : "DEFAULT_POWERSHELL", "HIGH", false, "");
            }
        }
        if (environment.cmd().available() && isSimpleWindowsCommand(value)) {
            return new ExecutionRoute(requestedValue, ExecBackend.CMD, "", "SIMPLE_WINDOWS_COMMAND", "MEDIUM", false, "");
        }
        return new ExecutionRoute(requestedValue, null, "", "NO_AVAILABLE_WINDOWS_BACKEND", "LOW", true,
                environment.powershellAvailable() ? "CMD_UNAVAILABLE" : "POWERSHELL_UNAVAILABLE");
    }

    public static boolean isPosix(String command) {
        String value = command == null ? "" : command;
        String lower = value.toLowerCase(Locale.ROOT);
        return POSIX_WORD.matcher(value).find()
                || lower.matches(".*(?:/etc/|/home/|/tmp/|/usr/|/var/).*")
                || value.contains("$(") || value.contains("&&") || value.contains("||")
                || value.contains(" 2>") || value.contains("`" ) || value.matches(".*(^|\\s)[|;<>](\\s|.*)");
    }

    public static boolean isWindows(String command) {
        String value = command == null ? "" : command;
        String lower = value.toLowerCase(Locale.ROOT);
        return WINDOWS_WORD.matcher(value).find() || lower.contains(".ps1") || lower.contains(".psm1")
                || lower.contains(".bat") || lower.contains(".cmd") || value.matches(".*(?i)[A-Z]:\\\\.*")
                || lower.contains("hkcu:") || lower.contains("hklm:") || lower.contains("注册表")
                || lower.contains("服务") || lower.contains("事件日志");
    }

    private static boolean isSimpleWindowsCommand(String command) {
        return command != null && command.trim().matches("(?is)^(dir|echo|type|where|set|ver|hostname|whoami)(?:\\s+.*)?$");
    }

    private static ExecutionRoute wsl(String requested, String configuredDistro, ExecutionEnvironmentSnapshot env) {
        if (!env.wsl().available()) return error(requested, "WSL_UNAVAILABLE");
        DistroCheck check = distroCheck(env, configuredDistro);
        if (configuredDistro != null && !configuredDistro.isBlank() && check.distro == null) {
            return error(requested, "DISTRO_UNAVAILABLE");
        }
        return check.distro == null ? error(requested, "NO_DEFAULT_DISTRO")
                : new ExecutionRoute(requested, ExecBackend.WSL, check.distro.name(), "EXPLICIT_WSL", "HIGH", false, "");
    }

    private static ExecutionRoute powershell(String requested, ExecutionEnvironmentSnapshot env) {
        return env.powershellAvailable()
                ? new ExecutionRoute(requested, ExecBackend.POWERSHELL, "", "EXPLICIT_POWERSHELL", "HIGH", false, "")
                : error(requested, "POWERSHELL_UNAVAILABLE");
    }

    private static ExecutionRoute cmd(String requested, ExecutionEnvironmentSnapshot env) {
        return env.cmd().available()
                ? new ExecutionRoute(requested, ExecBackend.CMD, "", "EXPLICIT_CMD", "HIGH", false, "")
                : error(requested, "CMD_UNAVAILABLE");
    }

    private static ExecutionRoute error(String requested, String code) {
        return new ExecutionRoute(requested, null, "", code, "HIGH", true, code);
    }

    private record DistroCheck(ExecutionEnvironmentSnapshot.Distro distro) { }
    private static DistroCheck distroCheck(ExecutionEnvironmentSnapshot env, String wanted) {
        return new DistroCheck(wanted == null || wanted.isBlank() ? env.defaultDistro() : env.distro(wanted));
    }
}
