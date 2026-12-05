package com.zl.ai.gladosclaw.execution;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Redacted, immutable capability registry used by routing and prompt construction. */
public record ExecutionEnvironmentSnapshot(
        String osName,
        String architecture,
        String user,
        String codePage,
        Shell cmd,
        Shell powershell,
        Shell pwsh,
        Wsl wsl,
        List<Distro> distros,
        String windowsWorkspace,
        String wslWorkspace,
        boolean workspaceMappable,
        String pathMappingReason,
        String outputCharset,
        Instant detectedAt) {

    public ExecutionEnvironmentSnapshot {
        osName = safe(osName);
        architecture = safe(architecture);
        user = safe(user);
        codePage = safe(codePage);
        cmd = cmd == null ? Shell.unavailable("CMD_UNAVAILABLE") : cmd;
        powershell = powershell == null ? Shell.unavailable("POWERSHELL_UNAVAILABLE") : powershell;
        pwsh = pwsh == null ? Shell.unavailable("POWERSHELL_UNAVAILABLE") : pwsh;
        wsl = wsl == null ? Wsl.unavailable("WSL_UNAVAILABLE") : wsl;
        distros = distros == null ? List.of() : List.copyOf(distros);
        windowsWorkspace = safe(windowsWorkspace);
        wslWorkspace = safe(wslWorkspace);
        pathMappingReason = safe(pathMappingReason);
        outputCharset = outputCharset == null || outputCharset.isBlank() ? "UTF-8" : outputCharset;
        detectedAt = detectedAt == null ? Instant.now() : detectedAt;
    }

    public boolean windows() { return osName.toLowerCase(java.util.Locale.ROOT).startsWith("windows"); }
    public boolean powershellAvailable() { return powershell.available() || pwsh.available(); }
    public Shell preferredPowerShell() {
        return pwsh.available() && !pwsh.executable().isBlank() ? pwsh : powershell;
    }
    public Distro distro(String name) {
        String wanted = name == null ? "" : name.trim();
        return distros.stream().filter(d -> d.name().equalsIgnoreCase(wanted)).findFirst().orElse(null);
    }
    public Distro defaultDistro() {
        if (!wsl.defaultDistro().isBlank()) return distro(wsl.defaultDistro());
        return distros.stream().filter(Distro::defaultDistro).findFirst().orElse(null);
    }

    public record Shell(String id, boolean available, String executable, String version,
                        String edition, String missingReason, long probeDurationMs) {
        public Shell {
            id = safe(id); executable = safe(executable); version = safe(version);
            edition = safe(edition); missingReason = safe(missingReason);
        }
        public static Shell unavailable(String reason) {
            return new Shell("", false, "", "", "", reason, 0);
        }
    }

    public record Wsl(boolean available, String executable, String version, String defaultDistro,
                      String missingReason, long probeDurationMs) {
        public Wsl {
            executable = safe(executable); version = safe(version); defaultDistro = safe(defaultDistro);
            missingReason = safe(missingReason);
        }
        public static Wsl unavailable(String reason) { return new Wsl(false, "", "", "", reason, 0); }
    }

    public record Distro(String name, int version, boolean defaultDistro, boolean available,
                         boolean running, Map<String, Boolean> capabilities) {
        public Distro {
            name = safe(name);
            capabilities = capabilities == null ? Map.of() : Map.copyOf(capabilities);
        }
        public boolean supports(String capability) { return capabilities.getOrDefault(capability, false); }
    }

    public static ExecutionEnvironmentSnapshot nativeEnvironment(String workspace) {
        return new ExecutionEnvironmentSnapshot(
                System.getProperty("os.name", ""), System.getProperty("os.arch", ""),
                System.getProperty("user.name", ""), "", 
                new Shell("native-sh", true, "/bin/sh", "", "", "", 0),
                Shell.unavailable("NOT_APPLICABLE"), Shell.unavailable("NOT_APPLICABLE"),
                Wsl.unavailable("NOT_APPLICABLE"), List.of(), workspace, "", false,
                "NOT_APPLICABLE", "UTF-8", Instant.now());
    }

    private static String safe(String value) { return value == null ? "" : value; }
}
