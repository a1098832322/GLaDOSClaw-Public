package com.zl.ai.gladosclaw.security;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Best-effort system sandbox selector. Linux uses bubblewrap and macOS uses
 * Seatbelt. Windows is deliberately reported unavailable until a backend can
 * provide a tested boundary; callers then use the configured application-level
 * fallback instead of claiming isolation.
 */
public final class SystemProcessSandboxProvider implements ProcessSandboxProvider {
    private final String osName;

    public SystemProcessSandboxProvider() {
        this(System.getProperty("os.name", ""));
    }

    SystemProcessSandboxProvider(String osName) {
        this.osName = osName == null ? "" : osName;
    }

    @Override
    public boolean isAvailable(SandboxMode mode) {
        if (mode == null || mode == SandboxMode.DANGER_FULL_ACCESS) return true;
        if (isWindows()) return false;
        if (isMac()) return findOnPath("sandbox-exec") != null;
        return isLinux() && findOnPath("bwrap") != null;
    }

    @Override
    public ConfinedCommand confine(String[] argv, SandboxInvocationPolicy policy)
            throws SandboxUnavailableException {
        if (policy.mode() == SandboxMode.DANGER_FULL_ACCESS) {
            return new ConfinedCommand(argv.clone(), Enforcement.PARTIAL, "disabled");
        }
        if (!isAvailable(policy.mode())) {
            throw new SandboxUnavailableException("No tested system sandbox backend for " + osName);
        }
        if (isMac()) return confineMac(argv, policy);
        if (isLinux()) return confineLinux(argv, policy);
        throw new SandboxUnavailableException("Unsupported operating system: " + osName);
    }

    private ConfinedCommand confineLinux(String[] argv, SandboxInvocationPolicy policy) {
        List<String> confined = new ArrayList<>();
        confined.add(findOnPath("bwrap"));
        confined.add("--die-with-parent");
        confined.add("--new-session");
        confined.add("--ro-bind");
        confined.add("/");
        confined.add("/");
        confined.add("--proc");
        confined.add("/proc");
        confined.add("--dev");
        confined.add("/dev");
        if (policy.mode() == SandboxMode.WORKSPACE_WRITE) {
            confined.add("--tmpfs");
            confined.add("/tmp");
        }
        confined.add("--chdir");
        confined.add(policy.workspaceRoot().toString());
        if (policy.mode() == SandboxMode.WORKSPACE_WRITE) {
            confined.add("--bind");
            confined.add(policy.workspaceRoot().toString());
            confined.add(policy.workspaceRoot().toString());
        }
        if (!policy.networkAllowed()) confined.add("--unshare-net");
        confined.add("--");
        for (String arg : argv) confined.add(arg);
        return new ConfinedCommand(confined.toArray(String[]::new), Enforcement.FULL, "bwrap");
    }

    private ConfinedCommand confineMac(String[] argv, SandboxInvocationPolicy policy) {
        String root = escape(policy.workspaceRoot().toString());
        StringBuilder profile = new StringBuilder("(version 1) (deny default) ")
                .append("(allow process*) (allow file-read*) ");
        if (policy.mode() == SandboxMode.WORKSPACE_WRITE) {
            profile.append("(allow file-write* (subpath \"").append(root).append("\")) ");
            profile.append("(allow file-write* (subpath \"/tmp\")) ");
        } else {
            profile.append("(allow file-write* (literal \"/dev/null\")) ");
        }
        if (policy.networkAllowed()) profile.append("(allow network*) ");
        List<String> confined = new ArrayList<>(List.of(findOnPath("sandbox-exec"), "-p", profile.toString()));
        for (String arg : argv) confined.add(arg);
        return new ConfinedCommand(confined.toArray(String[]::new), Enforcement.FULL, "seatbelt");
    }

    private String findOnPath(String command) {
        String path = System.getenv("PATH");
        if (path == null) return null;
        for (String dir : path.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
            if (dir == null || dir.isBlank()) continue;
            Path candidate = Path.of(dir, command);
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) return candidate.toString();
        }
        return null;
    }

    private boolean isWindows() { return osName.toLowerCase(Locale.ROOT).contains("win"); }
    private boolean isMac() { return osName.toLowerCase(Locale.ROOT).contains("mac"); }
    private boolean isLinux() { return osName.toLowerCase(Locale.ROOT).contains("linux"); }
    private static String escape(String value) { return value.replace("\\", "\\\\").replace("\"", "\\\""); }
}
