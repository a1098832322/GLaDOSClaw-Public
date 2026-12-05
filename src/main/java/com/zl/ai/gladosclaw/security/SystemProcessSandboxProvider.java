package com.zl.ai.gladosclaw.security;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Best-effort system sandbox selector. Linux uses bubblewrap, macOS uses
 * Seatbelt, and Windows uses a restricted-token write boundary.
 *
 * <p>The provider now reports a concrete {@link SandboxCapabilities} matrix per
 * platform instead of a single {@code isAvailable()} boolean (§4.0). The matrix
 * is honest: read isolation is only "partial" (sensitive-path masking, never a
 * full read boundary), Windows reports open read/network, and every gap is
 * listed in {@code knownGaps}.</p>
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
        if (isWindows()) return windowsBackendAvailable();
        if (isMac()) return findOnPath("sandbox-exec") != null;
        return isLinux() && findOnPath("bwrap") != null;
    }

    @Override
    public String backendName() {
        if (isWindows()) return windowsBackendAvailable() ? "windows-acl" : "none";
        if (isMac()) return findOnPath("sandbox-exec") != null ? "seatbelt" : "none";
        if (isLinux()) return findOnPath("bwrap") != null ? "bwrap" : "none";
        return "none";
    }

    /**
     * The concrete capability matrix this backend can enforce (§4.0).
     *
     * <p>Read isolation is reported as {@code PARTIAL} on macOS/Linux because we
     * mask only sensitive paths, not the whole filesystem. Windows reports read
     * and network as open because a restricted token only constrains writes.</p>
     */
    @Override
    public SandboxCapabilities capabilities(SandboxMode mode) {
        if (mode == null || mode == SandboxMode.DANGER_FULL_ACCESS) {
            return new SandboxCapabilities(false, SandboxCapabilities.ReadConfined.NONE,
                    false, false, false, Enforcement.NONE, "disabled",
                    List.of("danger-full-access mode: no sandbox boundary applied"));
        }
        if (isMac() && findOnPath("sandbox-exec") != null) {
            List<String> gaps = new ArrayList<>();
            gaps.add("进程创建未隔离：(allow process*) 全放开");
            gaps.add("读隔离仅遮蔽敏感路径，其余文件可读");
            gaps.add("删除隔离依赖只读挂载，非显式 ACL");
            return new SandboxCapabilities(true, SandboxCapabilities.ReadConfined.PARTIAL,
                    true, false, false, Enforcement.PARTIAL, "seatbelt", gaps);
        }
        if (isLinux() && findOnPath("bwrap") != null) {
            List<String> gaps = new ArrayList<>();
            gaps.add("进程隔离仅生命周期约束，未限制子进程创建");
            gaps.add("读隔离仅遮蔽敏感路径，其余文件可读");
            gaps.add("删除隔离依赖只读挂载，非显式 ACL");
            return new SandboxCapabilities(true, SandboxCapabilities.ReadConfined.PARTIAL,
                    true, false, false, Enforcement.PARTIAL, "bwrap", gaps);
        }
        if (isWindows() && windowsBackendAvailable()) {
            List<String> gaps = new ArrayList<>();
            gaps.add("读不受限：受限令牌只约束写");
            gaps.add("网络不受限");
            gaps.add("NTFS 硬链接别名可绕过路径边界");
            gaps.add("权限宽松目录可能静默削弱边界");
            return new SandboxCapabilities(true, SandboxCapabilities.ReadConfined.NONE,
                    false, false, true, Enforcement.PARTIAL, "windows-acl", gaps);
        }
        return new SandboxCapabilities(false, SandboxCapabilities.ReadConfined.NONE,
                false, false, false, Enforcement.NONE, "none",
                List.of("no system sandbox backend for " + osName));
    }

    @Override
    public ConfinedCommand confine(String[] argv, SandboxInvocationPolicy policy)
            throws SandboxUnavailableException {
        if (policy.mode() == SandboxMode.DANGER_FULL_ACCESS) {
            return new ConfinedCommand(argv.clone(), Enforcement.NONE, "disabled");
        }
        if (!isAvailable(policy.mode())) {
            throw new SandboxUnavailableException("No tested system sandbox backend for " + osName);
        }
        if (isMac()) return confineMac(argv, policy);
        if (isLinux()) return confineLinux(argv, policy);
        if (isWindows()) return confineWindows(argv, policy);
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
        // Read isolation (R-S5): mask sensitive paths with an empty tmpfs so their
        // contents are invisible inside the sandbox. Applied after --ro-bind / and
        // before --chdir; bwrap's later bindings override earlier ones.
        if (!policy.allowReadAll()) {
            for (String marker : SensitivePathMarkers.MARKERS) {
                Path masked = resolveSensitivePath(marker);
                if (masked == null) continue;
                confined.add("--tmpfs");
                confined.add(masked.toString());
            }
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
        return new ConfinedCommand(confined.toArray(String[]::new), Enforcement.PARTIAL, "bwrap");
    }

    private ConfinedCommand confineMac(String[] argv, SandboxInvocationPolicy policy) {
        String root = escape(policy.workspaceRoot().toString());
        StringBuilder profile = new StringBuilder("(version 1) (deny default) ")
                .append("(allow process*) ");
        if (policy.allowReadAll()) {
            // Escape hatch (E4): read isolation off — read anything (current behavior).
            profile.append("(allow file-read*) ");
        } else {
            // Read isolation (R-S3): whitelist workspace + system runtime paths, then
            // explicitly deny sensitive paths so credentials cannot be read.
            profile.append("(allow file-read* (subpath \"").append(root).append("\")) ");
            profile.append("(allow file-read* (subpath \"/usr\")) ")
                    .append("(allow file-read* (subpath \"/System\")) ")
                    .append("(allow file-read* (subpath \"/bin\")) ")
                    .append("(allow file-read* (subpath \"/sbin\")) ")
                    .append("(allow file-read* (subpath \"/Library\")) ")
                    .append("(allow file-read* (subpath \"/Applications\")) ")
                    .append("(allow file-read* (subpath \"/private/tmp\")) ")
                    .append("(allow file-read* (subpath \"/tmp\")) ")
                    .append("(allow file-read* (subpath \"/private/var/folders\")) ");
            for (String marker : SensitivePathMarkers.MARKERS) {
                Path masked = resolveSensitivePath(marker);
                if (masked == null) continue;
                profile.append("(deny file-read* (subpath \"").append(escape(masked.toString())).append("\")) ");
            }
        }
        if (policy.mode() == SandboxMode.WORKSPACE_WRITE) {
            profile.append("(allow file-write* (subpath \"").append(root).append("\")) ");
            // R-S4: macOS /tmp is a symlink to /private/tmp; authorize the real path too.
            profile.append("(allow file-write* (subpath \"/tmp\")) ");
            profile.append("(allow file-write* (subpath \"/private/tmp\")) ");
            profile.append("(allow file-write* (subpath \"/private/var/folders\")) ");
        } else {
            profile.append("(allow file-write* (literal \"/dev/null\")) ");
        }
        if (policy.networkAllowed()) profile.append("(allow network*) ");
        List<String> confined = new ArrayList<>(List.of(findOnPath("sandbox-exec"), "-p", profile.toString()));
        for (String arg : argv) confined.add(arg);
        return new ConfinedCommand(confined.toArray(String[]::new), Enforcement.PARTIAL, "seatbelt");
    }

    /**
     * Windows restricted-token write isolation (R-S6). Without a native token
     * boundary we are honest about the gap and fail closed rather than claim
     * isolation (§A1). The backend is reported available only when the native
     * helper is present; otherwise confine() refuses like before.
     */
    private ConfinedCommand confineWindows(String[] argv, SandboxInvocationPolicy policy)
            throws SandboxUnavailableException {
        WindowsRestrictedTokenSandbox windows = WindowsRestrictedTokenSandbox.resolve();
        if (windows == null) {
            throw new SandboxUnavailableException(
                    "Windows restricted-token backend unavailable; exec 拒绝执行（仅限制写入、不限制读取）");
        }
        String[] confined = windows.confine(argv, policy);
        return new ConfinedCommand(confined, Enforcement.PARTIAL, "windows-acl");
    }

    private boolean windowsBackendAvailable() {
        return isWindows() && WindowsRestrictedTokenSandbox.resolve() != null;
    }

    /**
     * Resolves a sensitive marker to an absolute path to mask. Markers are path
     * fragments (e.g. {@code /.ssh}); only absolute, home-relative fragments are
     * turned into real paths. Returns {@code null} for markers that do not map to
     * a concrete host path on this machine (e.g. {@code /etc/} on a non-existent
     * prefix) so we never mask a wrong path.
     */
    static Path resolveSensitivePath(String marker) {
        if (marker == null || marker.isBlank()) return null;
        String home = System.getProperty("user.home");
        // Markers beginning with '/.' (and private key names) are intentionally
        // home-relative.  Treating '/.ssh' as a host-root path silently disabled
        // masking for the user's real ~/.ssh directory.
        String candidate = isHomeRelativeMarker(marker) ? home + marker : marker;
        try {
            Path path = Path.of(candidate);
            // Only mask paths that exist; masking a non-existent path is a no-op
            // and can confuse tools probing for directories.
            if (!Files.exists(path)) return null;
            return path.toRealPath();
        } catch (RuntimeException | IOException e) {
            return null;
        }
    }

    private static boolean isHomeRelativeMarker(String marker) {
        return marker.startsWith("/.") || marker.startsWith("/id_");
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
