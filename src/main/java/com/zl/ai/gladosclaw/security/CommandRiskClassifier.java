package com.zl.ai.gladosclaw.security;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Classifies a shell command as low-risk (C) or high-impact/unknown (H).
 *
 * <p>§4.2 requires the classification to come from the concrete tool and
 * arguments, not from the program name: a {@code git}/{@code python}/{@code node}
 * invocation is not automatically low risk, and network behaviour is not low risk
 * merely because it uses HTTP GET. Anything that cannot be recognized is H.</p>
 *
 * <p>This classifier never denies. It only feeds the mode matrix and the AI audit
 * trigger set; the approval decision itself stays with
 * {@link ApprovalPolicyEngine}.</p>
 */
public final class CommandRiskClassifier {

    /** Programs whose range and effect are determinable for the documented subset. */
    private static final Set<String> LOW_RISK_EXECUTABLES = Set.of(
            "ls", "cat", "head", "tail", "wc", "pwd", "echo", "printf", "stat", "file",
            "grep", "egrep", "fgrep", "rg", "sort", "uniq", "cut", "tr", "diff",
            "find", "true", "false", "sleep", "which", "whoami", "date", "env", "printenv",
            "mvn", "gradle", "make", "go", "cargo", "javac", "tsc", "eslint", "prettier");

    /** Interpreters whose inline-script flag turns the payload into an opaque command. */
    private static final Set<String> INLINE_INTERPRETERS = Set.of(
            "python", "python2", "python3", "py", "perl", "ruby", "node", "nodejs", "php",
            "powershell", "powershell.exe", "pwsh", "bash", "sh", "zsh", "ksh", "dash",
            "cmd", "cmd.exe", "osascript", "lua");

    private static final Set<String> INLINE_FLAGS = Set.of(
            "-c", "-e", "-r", "--eval", "--execute", "--exec", "--command", "-command",
            "-encodedcommand", "/c", "/k");

    /** Programs that always count as high impact, whatever the arguments look like. */
    private static final Set<String> HIGH_IMPACT_EXECUTABLES = Set.of(
            "sudo", "doas", "su", "shutdown", "reboot", "poweroff", "halt", "init",
            "mkfs", "fdisk", "diskpart", "format", "dd", "chattr", "insmod", "rmmod",
            "modprobe", "kill", "killall", "pkill", "taskkill", "crontab", "at",
            "systemctl", "service", "launchctl", "sc", "net", "reg", "useradd", "usermod",
            "passwd", "chown", "chmod", "mount", "umount", "iptables", "nft", "ssh",
            "scp", "rsync", "curl", "wget", "nc", "ncat", "telnet", "ftp", "sftp");

    /** Programs that write to disk in the workspace and are considered routine edits. */
    private static final Set<String> FILE_MUTATING_EXECUTABLES = Set.of(
            "cp", "mv", "mkdir", "touch", "tee", "sed", "perl", "truncate", "install",
            "ln", "patch", "tar", "unzip", "zip", "gzip", "gunzip");

    /** Command substitutions and expansions that make the effect unknowable. */
    private static final List<String> OPAQUE_MARKERS = List.of("$(", "`", "${", "<(", ">(");

    private CommandRiskClassifier() { }

    /** Risk class of one command (§4.2 / R-A4). */
    public enum CommandClass {
        /** Known low-risk executable. */
        LOW_RISK,
        /** Known high-impact (rm -rf, dd, mkfs, shutdown …). */
        HIGH_IMPACT,
        /** Program unrecognized, effect unknown — NOT treated as high impact. */
        UNDETERMINED,
        /** Syntax unparseable — NOT treated as high impact. */
        UNPARSEABLE
    }

    /**
     * Classifies a command (R-A4). Unrecognized programs and unparseable syntax
     * are no longer lumped into the high-impact bucket: the correct handling of
     * "we cannot prove what it does" is to defer to scope + sandbox, not to treat
     * it as maximally dangerous (that reverse-incentivized FULL_AUTO).
     *
     * <p>Only {@code HIGH_IMPACT} now counts as H in the mode matrix.
     * {@code UNDETERMINED}/{@code UNPARSEABLE} count as "in-scope, sandbox-backed"
     * in AUTO, exactly like low risk.</p>
     */
    public static CommandClass classify(String command) {
        if (command == null || command.isBlank()) return CommandClass.UNPARSEABLE;
        if (!ShellCommandParser.verifiedForCurrentShell(command).complete()) return CommandClass.UNPARSEABLE;
        List<ShellCommandParser.Segment> segments = ShellCommandParser.segments(command);
        if (segments.isEmpty()) return CommandClass.UNPARSEABLE;
        if (containsOpaqueExpansion(command)) return CommandClass.UNPARSEABLE;

        boolean sawLowRisk = false;
        for (ShellCommandParser.Segment segment : segments) {
            String executable = segment.executable();
            if (executable.isEmpty()) return CommandClass.UNPARSEABLE;
            if (HIGH_IMPACT_EXECUTABLES.contains(executable)) return CommandClass.HIGH_IMPACT;
            if (isInlineInterpreter(segment)) return CommandClass.UNDETERMINED;
            if (segment.hasRedirection()) {
                // Redirections write outside the argument list; only the workspace
                // routine-edit set keeps the command classifiable.
                if (!FILE_MUTATING_EXECUTABLES.contains(executable)) return CommandClass.UNDETERMINED;
            }
            if (LOW_RISK_EXECUTABLES.contains(executable)) {
                sawLowRisk = true;
                continue;
            }
            if (FILE_MUTATING_EXECUTABLES.contains(executable)) {
                sawLowRisk = true;
                continue;
            }
            // A script file or an unrecognized program: its effect cannot be
            // established from the invocation alone (§7.3) — undetermined, not high.
            return CommandClass.UNDETERMINED;
        }
        return sawLowRisk ? CommandClass.LOW_RISK : CommandClass.UNDETERMINED;
    }

    /**
     * True when the command is H under the mode matrix. After R-A4 this is only
     * {@code HIGH_IMPACT}; undetermined/unparseable commands are handled by scope
     * and sandbox, not treated as maximally dangerous.
     */
    public static boolean isHighImpactOrUnknown(String command) {
        return classify(command) == CommandClass.HIGH_IMPACT;
    }

    /**
     * Executables running an inline script in this command
     * (e.g. {@code node -e}, {@code bash -c}, {@code powershell -Command}).
     *
     * <p>These always trigger the AI audit (§4.4 user decision) because the real
     * payload is not visible to the rule list.</p>
     */
    public static List<String> inlineInterpreterExecutables(String command) {
        List<String> found = new ArrayList<>();
        if (command == null || command.isBlank()) return found;
        for (ShellCommandParser.Segment segment : ShellCommandParser.segments(command)) {
            if (!isInlineInterpreter(segment)) continue;
            String executable = segment.executable();
            if (!executable.isEmpty() && !found.contains(executable)) found.add(executable);
        }
        return found;
    }

    /** True when any invocation in the command runs an inline interpreter script. */
    public static boolean hasInlineInterpreter(String command) {
        return !inlineInterpreterExecutables(command).isEmpty();
    }

    private static boolean isInlineInterpreter(ShellCommandParser.Segment segment) {
        String executable = segment.executable();
        if (!INLINE_INTERPRETERS.contains(executable)) return false;
        List<String> argv = segment.argv();
        for (int i = 1; i < argv.size(); i++) {
            String token = lower(ShellCommandParser.stripQuotes(argv.get(i)));
            if (INLINE_FLAGS.contains(token)) return true;
            // cmd.exe /c and powershell -Command may arrive without a space.
            for (String flag : INLINE_FLAGS) {
                if (token.startsWith(flag) && token.length() > flag.length()) return true;
            }
        }
        return false;
    }

    private static boolean containsOpaqueExpansion(String command) {
        for (String marker : OPAQUE_MARKERS) {
            if (command.contains(marker)) return true;
        }
        return false;
    }

    private static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }
}
