package com.zl.ai.gladosclaw.security;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Recognizes the deliberately small command subset useful for source audits.
 *
 * <p>This is not a shell parser and must not be used as a general command
 * authorizer. It only recognizes commands whose individual stages are known
 * to read and print workspace content. Anything ambiguous is rejected.</p>
 */
public final class CommandCapabilityClassifier {
    private static final Set<String> READ_ONLY_EXECUTABLES = Set.of(
            "cat", "head", "tail", "sed", "rg", "grep", "egrep", "fgrep",
            "find", "ls", "stat", "file", "wc", "pwd");
    private static final Set<String> READ_ONLY_GIT_COMMANDS = Set.of(
            "status", "log", "show", "diff", "branch", "rev-parse", "ls-files",
            "ls-tree", "tag", "describe");
    private static final Set<String> FORBIDDEN_TOKENS = Set.of(
            "xargs", "tee", "sh", "bash", "zsh", "fish", "dash", "env", "eval",
            "source", "python", "python3", "node", "nodejs", "ruby", "perl",
            "php", "mvn", "gradle", "make", "npm", "pnpm", "yarn", "pip", "uv");

    private CommandCapabilityClassifier() { }

    /** Returns true only for a workspace-scoped, read-only inspection command. */
    public static boolean isReadOnlyInspection(OperationDescriptor operation) {
        if (operation == null
                || operation.operationKind() != OperationDescriptor.OperationKind.PROCESS_EXECUTION
                || !operation.withinWorkspace()
                || operation.write() || operation.delete() || operation.externalSideEffect()
                || !operation.networkTargets().isEmpty()
                || operation.argv().size() != 1
                || ShellCommandParser.incomplete(operation)
                || operation.cwd().isBlank()) return false;
        return isReadOnlyInspection(operation.argv().get(0), operation.cwd());
    }

    /** Stable range key for a grant that covers the same audit workspace. */
    public static String capabilityScope(OperationDescriptor operation) {
        if (!isReadOnlyInspection(operation)) return "";
        return "READ_ONLY_INSPECTION\u001f" + normalize(operation.cwd());
    }

    private static boolean isReadOnlyInspection(String command, String cwd) {
        if (command == null || command.isBlank()) return false;
        Path workspace;
        try {
            workspace = Path.of(cwd).toAbsolutePath().normalize();
        } catch (RuntimeException ignored) {
            return false;
        }
        List<String> tokens = tokenize(command);
        if (tokens.isEmpty()) return false;
        List<String> stage = new ArrayList<>();
        boolean sawStage = false;
        for (String token : tokens) {
            if ("|".equals(token)) {
                if (!validStage(stage, workspace)) return false;
                sawStage = true;
                stage.clear();
            } else {
                stage.add(token);
            }
        }
        return validStage(stage, workspace) && (sawStage || !stage.isEmpty());
    }

    private static boolean validStage(List<String> tokens, Path workspace) {
        if (tokens == null || tokens.isEmpty()) return false;
        for (String token : tokens) {
            if (FORBIDDEN_TOKENS.contains(lower(token))
                    || token.contains("$(") || token.contains("`")
                    || token.equals(";") || token.equals("&&") || token.equals("||")
                    || token.equals("&") || token.equals(">") || token.equals(">>")
                    || token.equals("<") || token.equals("<<")) return false;
            if (token.equals("-exec") || token.equals("-execdir") || token.equals("-delete")
                    || token.equals("-ok") || token.equals("-okdir") || token.equals("-fls")
                    || token.equals("-fprint") || token.equals("-fprint0")) return false;
            if (token.equals("-i") || token.equals("--in-place")) return false;
            if (looksLikeOutsidePath(token, workspace)) return false;
        }
        String executable = executable(tokens.get(0));
        if ("git".equals(executable)) return readOnlyGit(tokens);
        if (!READ_ONLY_EXECUTABLES.contains(executable)) return false;
        if ("sed".equals(executable)) {
            for (String token : tokens) {
                if (token.matches("(?is).*\\bw\\s+[^ ]+.*")) return false;
            }
        }
        return true;
    }

    private static boolean readOnlyGit(List<String> tokens) {
        if (tokens.stream().anyMatch(token -> token.equals("-c")
                || token.equals("--config-env") || token.equals("--exec-path"))) return false;
        for (int i = 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if (!token.startsWith("-")) return READ_ONLY_GIT_COMMANDS.contains(lower(token));
        }
        return false;
    }

    private static boolean looksLikeOutsidePath(String token, Path workspace) {
        String value = stripQuotes(token);
        if (value.isBlank() || value.startsWith("-") || value.contains("=")
                || value.matches("^[A-Za-z_][A-Za-z0-9_]*$")) return false;
        if (value.equals(".") || value.equals("..")) return value.equals("..");
        if (value.contains("/../") || value.contains("\\..\\") || value.startsWith("../")
                || value.startsWith("..\\")) return true;
        try {
            Path path = Path.of(value);
            if (!path.isAbsolute()) return false;
            return !path.normalize().startsWith(workspace);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static List<String> tokenize(String command) {
        List<String> result = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        boolean escaped = false;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (escaped) {
                current.append(c);
                escaped = false;
                continue;
            }
            if (c == '\\' && quote != '\'') {
                escaped = true;
                current.append(c);
                continue;
            }
            if (quote != 0) {
                current.append(c);
                if (c == quote) quote = 0;
                continue;
            }
            if (c == '\'' || c == '"') {
                quote = c;
                current.append(c);
            } else if (Character.isWhitespace(c)) {
                flush(result, current);
            } else if (c == '|') {
                flush(result, current);
                result.add("|");
            } else if (c == ';' || c == '&' || c == '>' || c == '<') {
                flush(result, current);
                result.add(String.valueOf(c));
            } else {
                current.append(c);
            }
        }
        if (quote != 0 || escaped) return List.of();
        flush(result, current);
        return result;
    }

    private static void flush(List<String> result, StringBuilder current) {
        if (current.length() > 0) {
            result.add(current.toString());
            current.setLength(0);
        }
    }

    private static String executable(String token) {
        String value = stripQuotes(token);
        int slash = Math.max(value.lastIndexOf('/'), value.lastIndexOf('\\'));
        return lower(slash >= 0 ? value.substring(slash + 1) : value);
    }

    private static String stripQuotes(String value) {
        if (value == null || value.length() < 2) return value == null ? "" : value;
        char first = value.charAt(0);
        char last = value.charAt(value.length() - 1);
        return (first == '\'' || first == '"') && first == last
                ? value.substring(1, value.length() - 1) : value;
    }

    private static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }

    private static String normalize(String value) {
        try { return Path.of(value).toAbsolutePath().normalize().toString(); }
        catch (RuntimeException ignored) { return value == null ? "" : value; }
    }
}
