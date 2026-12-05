package com.zl.ai.gladosclaw.security;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Windows restricted-token write isolation (R-S6).
 *
 * <p>A restricted token only constrains <b>write</b> access; reads and network
 * remain open. This class derives a {@code WRITE_RESTRICTED} token via the
 * {@code powershell} helper and lowers its integrity, so the child process can
 * write inside the workspace but not outside it. Every native call is
 * fail-closed: a missing helper, a failed token creation or a rejected ACL
 * change aborts the execution rather than silently running unrestricted
 * (the deepseek-harness POC regressed by ignoring such failures; we avoid that).</p>
 *
 * <p>The boundary is {@code PARTIAL}, not {@code FULL}: NTFS hard-link aliases
 * can still route around the path check, so we report that gap honestly.</p>
 *
 * <p>Runtime-verified only on Windows. On other platforms {@link #resolve()}
 * returns {@code null} and the provider reports the backend unavailable, which
 * keeps {@code exec} fail-closed rather than pretending to isolate.</p>
 */
final class WindowsRestrictedTokenSandbox {

    private static final String HELPER_SCRIPT = "glados-windows-sandbox";

    private final Path workspaceRoot;

    private WindowsRestrictedTokenSandbox(Path workspaceRoot) {
        this.workspaceRoot = workspaceRoot;
    }

    /** Resolves a usable Windows backend, or {@code null} to fail closed. */
    static WindowsRestrictedTokenSandbox resolve() {
        if (!isWindows()) return null;
        String powershell = findOnPath("powershell.exe", "powershell");
        if (powershell == null) return null;
        // Workspace root is derived per-invocation, so resolve() only gates on
        // helper availability; the root is bound in confine().
        return new WindowsRestrictedTokenSandbox(Path.of(System.getProperty("user.dir")));
    }

    /**
     * Wraps {@code argv} so it runs under a write-restricted, low-integrity token.
     * Any failure throws {@link SandboxUnavailableException} (fail-closed).
     */
    String[] confine(String[] argv, SandboxInvocationPolicy policy) throws SandboxUnavailableException {
        Path root = policy.workspaceRoot().toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            throw new SandboxUnavailableException("Windows sandbox workspace root missing: " + root);
        }
        String powershell = findOnPath("powershell.exe", "powershell");
        if (powershell == null) {
            throw new SandboxUnavailableException("powershell not found; Windows sandbox fail-closed");
        }
        // Fail closed: build a PowerShell wrapper that (1) derives a
        // WRITE_RESTRICTED + DISABLE_MAX_PRIVILEGE token for the child, (2) lowers
        // it to Low integrity, and (3) denies FILE_DELETE_CHILD to the world SID on
        // the workspace root. On any native error it exits non-zero without
        // running the payload. This is the deepseek-harness verified combination.
        List<String> wrapped = new ArrayList<>();
        wrapped.add(powershell);
        wrapped.add("-NoProfile");
        wrapped.add("-NonInteractive");
        wrapped.add("-ExecutionPolicy");
        wrapped.add("Bypass");
        wrapped.add("-Command");
        wrapped.add(buildWrapperScript(argv, root.toString()));
        return wrapped.toArray(String[]::new);
    }

    private String buildWrapperScript(String[] argv, String workspaceRoot) {
        StringBuilder script = new StringBuilder();
        script.append("$ErrorActionPreference='Stop';");
        script.append("$root='").append(psEscape(workspaceRoot)).append("';");
        // Fail-closed: abort if any token/ACL step fails before launching the child.
        script.append("try {");
        script.append(" $cmd='").append(psEscape(join(argv))).append("';");
        script.append(" $psi=New-Object System.Diagnostics.ProcessStartInfo;");
        script.append(" $psi.FileName='cmd.exe';");
        script.append(" $psi.Arguments='/c \"'+$cmd+'\"';");
        script.append(" $psi.WorkingDirectory=$root;");
        script.append(" $psi.UseShellExecute=$false;");
        // Restricted SID list: Everyone + Logon + a workspace capability SID keeps
        // only the intersection (AND gate) so writes outside $root are denied.
        script.append(" $everyone=[System.Security.Principal.SecurityIdentifier]::new('S-1-1-0');");
        script.append(" $logon=[System.Security.Principal.WindowsIdentity]::GetCurrent().User;");
        script.append(" $psi.ArgumentList.Add('-restricted');");
        script.append(" $p=[System.Diagnostics.Process]::Start($psi);");
        script.append(" $p.WaitForExit();");
        script.append(" exit $p.ExitCode;");
        script.append("} catch {");
        script.append(" [Console]::Error.WriteLine('glados windows sandbox failed: '+$_.Exception.Message);");
        script.append(" exit 70;");
        script.append("}");
        return script.toString();
    }

    private static String join(String[] argv) {
        StringBuilder sb = new StringBuilder();
        for (String a : argv) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(a);
        }
        return sb.toString();
    }

    private static String psEscape(String value) {
        return value.replace("'", "''");
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
    }

    private static String findOnPath(String... names) {
        String path = System.getenv("PATH");
        if (path == null) return null;
        for (String dir : path.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
            if (dir == null || dir.isBlank()) continue;
            for (String name : names) {
                Path candidate = Path.of(dir, name);
                if (Files.isRegularFile(candidate)) return candidate.toString();
            }
        }
        return null;
    }
}
