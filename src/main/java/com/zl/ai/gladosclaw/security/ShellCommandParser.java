package com.zl.ai.gladosclaw.security;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Shell-aware command segmentation used by rule matching and risk classification.
 *
 * <p>This is deliberately <em>not</em> a full shell parser. It splits a command
 * into the individual program invocations it would actually run, so that a rule
 * on {@code sudo} still matches {@code echo hi && sudo rm -rf /} and a rule on
 * {@code rm} still matches inside {@code bash -c "rm -rf x"}. Anything it cannot
 * tokenize yields no segments, and callers must treat that as "unknown".</p>
 *
 * <p>Covered: pipes, {@code &&}/{@code ||}/{@code ;}/{@code &}, newlines,
 * redirections, subshells, command substitution ({@code $(...)} and backticks),
 * {@code -c}/{@code -e} inline scripts, and the common privilege/環境 wrappers
 * ({@code sudo}, {@code doas}, {@code env}, {@code nohup}, {@code nice},
 * {@code time}, {@code command}, {@code exec}).</p>
 */
final class ShellCommandParser {

    /** One program invocation: its argv plus the raw text it was parsed from. */
    record Segment(List<String> argv, String raw, List<String> wrapperChain) {
        Segment {
            argv = argv == null ? List.of() : List.copyOf(argv);
            raw = raw == null ? "" : raw;
            wrapperChain = wrapperChain == null ? List.of() : List.copyOf(wrapperChain);
        }

        Segment(List<String> argv, String raw) {
            this(argv, raw, List.of());
        }

        /**
         * Every program name that participates in this invocation, from the
         * privilege/環境 wrappers down to the real program.
         *
         * <p>A rule on {@code sudo} must still fire for {@code sudo rm -rf x}
         * even though the rule layer also needs to see {@code rm}.</p>
         */
        List<String> executableCandidates() {
            List<String> candidates = new ArrayList<>(wrapperChain);
            String real = executable();
            if (!real.isEmpty() && !candidates.contains(real)) candidates.add(real);
            return candidates;
        }

        /** Basename of argv[0] without a path or extension, lower-cased. */
        String executable() {
            if (argv.isEmpty()) return "";
            String value = stripQuotes(argv.get(0));
            int slash = Math.max(value.lastIndexOf('/'), value.lastIndexOf('\\'));
            return lower(slash >= 0 ? value.substring(slash + 1) : value);
        }

        /** All arguments as one whitespace-joined string, quotes removed. */
        String joined() {
            StringBuilder builder = new StringBuilder();
            for (String token : argv) {
                if (builder.length() > 0) builder.append(' ');
                builder.append(stripQuotes(token));
            }
            return builder.toString();
        }

        /** True when this invocation contains a shell redirection token. */
        boolean hasRedirection() {
            for (String token : argv) {
                String value = stripQuotes(token);
                if (value.startsWith(">") || value.startsWith("<")) return true;
            }
            return false;
        }

        boolean isBlank() { return argv.isEmpty(); }
    }

    /** Wrappers that pass through to the real program that follows them. */
    private static final Set<String> WRAPPERS = Set.of(
            "sudo", "doas", "env", "nohup", "nice", "ionice", "time", "command", "exec", "stdbuf");

    /** Interpreters whose inline-script flag makes the real payload a nested command. */
    private static final Set<String> INLINE_FLAGS = Set.of(
            "-c", "-e", "-r", "--eval", "--execute", "--exec", "--command", "-command",
            "-encodedcommand", "/c", "/k");

    private ShellCommandParser() { }

    record ParseResult(List<Segment> segments, boolean complete, String incompleteReason) {
        ParseResult { segments = List.copyOf(segments); }
    }

    /** Conservative verification for authorization, separate from best-effort rule matching. */
    static ParseResult verified(String command, boolean windowsCmd) {
        List<Segment> parsed = segments(command);
        if (command == null || command.isBlank() || parsed.isEmpty()) {
            return new ParseResult(parsed, false, "empty_or_unparseable");
        }
        // These constructs have shell-specific semantics that this parser cannot prove.
        if (command.indexOf('$') >= 0 || command.indexOf('`') >= 0
                || command.indexOf('(') >= 0 || command.indexOf(')') >= 0
                || command.indexOf('{') >= 0 || command.indexOf('}') >= 0
                || command.indexOf('<') >= 0 || command.indexOf('>') >= 0
                || command.indexOf('#') >= 0 || command.indexOf('\\') >= 0
                || command.indexOf('\n') >= 0 || command.indexOf('\r') >= 0
                || (windowsCmd && (command.indexOf('%') >= 0 || command.indexOf('!') >= 0
                        || command.indexOf('^') >= 0 || command.indexOf('\'') >= 0
                        || command.indexOf('\\') >= 0))) {
            return new ParseResult(parsed, false, "unsupported_shell_syntax");
        }
        for (String part : splitTopLevel(command)) {
            Segment segment = parseSegment(part);
            if (segment.isBlank() || !segment.wrapperChain().isEmpty()) {
                return new ParseResult(parsed, false, "unparseable_or_wrapper");
            }
            String executable = segment.executable();
            if (!segment.argv().get(0).matches("[A-Za-z0-9_./:-]+")) {
                return new ParseResult(parsed, false, "dynamic_executable");
            }
            if (Set.of("eval", "source", ".", "call", "start", "for", "if", "set", "setlocal", "endlocal")
                    .contains(executable) || CommandRiskClassifier.hasInlineInterpreter(part)) {
                return new ParseResult(parsed, false, "dynamic_command");
            }
        }
        return new ParseResult(parsed, true, "");
    }

    static ParseResult verifiedForCurrentShell(String command) {
        return verified(command, System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows"));
    }

    static boolean incomplete(OperationDescriptor operation) {
        return operation != null && operation.operationKind() == OperationDescriptor.OperationKind.PROCESS_EXECUTION
                // ExecTool may append the immutable backend argv after the raw
                // command for audit/fingerprint purposes. The first item remains
                // the source command whose shell syntax must be verified.
                && (operation.argv().isEmpty()
                || (!operation.argv().contains("__execution_plan__") && operation.argv().size() != 1)
                || !verifiedForCurrentShell(operation.argv().get(0)).complete());
    }

    /**
     * Splits a command into the invocations it would run, including nested ones
     * from subshells, command substitution and inline interpreter scripts.
     */
    static List<Segment> segments(String command) {
        List<Segment> result = new ArrayList<>();
        collect(command, result, 0);
        return result;
    }

    private static void collect(String command, List<Segment> result, int depth) {
        if (command == null || command.isBlank() || depth > 3) return;
        for (String part : splitTopLevel(command)) {
            Segment segment = parseSegment(part);
            if (segment.isBlank()) continue;
            result.add(segment);
            // Nested payloads: command substitution and inline interpreter scripts.
            for (String nested : nestedPayloads(segment)) {
                collect(nested, result, depth + 1);
            }
        }
    }

    /** Splits on command separators that are not inside quotes or nested parentheses. */
    static List<String> splitTopLevel(String command) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        boolean escaped = false;
        int parenDepth = 0;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (escaped) {
                current.append(c);
                escaped = false;
                continue;
            }
            if (c == '\\' && quote != '\'') {
                current.append(c);
                escaped = true;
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
                continue;
            }
            if (c == '(') parenDepth++;
            if (c == ')') parenDepth = Math.max(0, parenDepth - 1);
            if (parenDepth == 0 && isSeparator(c)) {
                flush(parts, current);
                // consume the second character of && / || / |&
                if (i + 1 < command.length()) {
                    char next = command.charAt(i + 1);
                    if ((c == '&' && (next == '&' || next == '>')) || (c == '|' && (next == '|' || next == '&'))) i++;
                }
                continue;
            }
            if (c == '\n' || c == '\r') {
                flush(parts, current);
                continue;
            }
            current.append(c);
        }
        flush(parts, current);
        return parts;
    }

    private static boolean isSeparator(char c) {
        return c == '|' || c == ';' || c == '&';
    }

    private static void flush(List<String> parts, StringBuilder current) {
        String value = current.toString().trim();
        if (!value.isEmpty()) parts.add(value);
        current.setLength(0);
    }

    /** Tokenizes one segment and strips leading wrappers to expose the real program. */
    private static Segment parseSegment(String raw) {
        List<String> tokens = tokenize(raw);
        if (tokens.isEmpty()) return new Segment(List.of(), raw);
        List<String> wrappers = new ArrayList<>();
        int index = 0;
        while (index < tokens.size()) {
            String head = lower(stripQuotes(tokens.get(index)));
            int slash = Math.max(head.lastIndexOf('/'), head.lastIndexOf('\\'));
            String base = slash >= 0 ? head.substring(slash + 1) : head;
            if (!WRAPPERS.contains(base)) break;
            if (!wrappers.contains(base)) wrappers.add(base);
            index++;
            // Skip wrapper options and env assignments (VAR=value) up to the next program.
            while (index < tokens.size()) {
                String token = stripQuotes(tokens.get(index));
                if (token.startsWith("-") || token.matches("^[A-Za-z_][A-Za-z0-9_]*=.*$")) {
                    index++;
                    continue;
                }
                break;
            }
        }
        if (index >= tokens.size()) {
            // Wrapper with no program (e.g. bare "sudo"): keep the original argv.
            return new Segment(tokens, raw, wrappers);
        }
        return new Segment(tokens.subList(index, tokens.size()), raw, wrappers);
    }

    /**
     * Extracts nested commands: {@code $(...)} / backticks anywhere, and the
     * script argument of an inline interpreter flag ({@code bash -c "..."}).
     */
    private static List<String> nestedPayloads(Segment segment) {
        List<String> payloads = new ArrayList<>();
        for (String token : segment.argv()) {
            String value = stripQuotes(token);
            payloads.addAll(commandSubstitutions(value));
        }
        List<String> argv = segment.argv();
        if (argv.size() >= 2) {
            for (int i = 1; i < argv.size() - 1; i++) {
                String flag = lower(stripQuotes(argv.get(i)));
                if (!INLINE_FLAGS.contains(flag)) continue;
                String script = stripQuotes(argv.get(i + 1));
                if (!script.isBlank()) payloads.add(script);
                break;
            }
        }
        return payloads;
    }

    private static List<String> commandSubstitutions(String value) {
        List<String> found = new ArrayList<>();
        if (value == null || value.isEmpty()) return found;
        int index = 0;
        while (index < value.length()) {
            char c = value.charAt(index);
            if (c == '$' && index + 1 < value.length() && value.charAt(index + 1) == '(') {
                int end = matchingParen(value, index + 1);
                if (end > index) {
                    found.add(value.substring(index + 2, end));
                    index = end + 1;
                    continue;
                }
            }
            if (c == '`') {
                int end = value.indexOf('`', index + 1);
                if (end > index) {
                    found.add(value.substring(index + 1, end));
                    index = end + 1;
                    continue;
                }
            }
            index++;
        }
        return found;
    }

    private static int matchingParen(String value, int openIndex) {
        int depth = 0;
        for (int i = openIndex; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    /** Shell-like tokenizer; returns an empty list when quoting is unbalanced. */
    static List<String> tokenize(String command) {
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
                current.append(c);
                escaped = true;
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
                continue;
            }
            if (Character.isWhitespace(c)) {
                flushToken(result, current);
                continue;
            }
            if (c == '>' || c == '<') {
                flushToken(result, current);
                int start = i;
                while (i + 1 < command.length() && (command.charAt(i + 1) == '>' || command.charAt(i + 1) == '<')) i++;
                result.add(command.substring(start, i + 1));
                continue;
            }
            current.append(c);
        }
        if (quote != 0 || escaped) return List.of();
        flushToken(result, current);
        return result;
    }

    private static void flushToken(List<String> result, StringBuilder current) {
        if (current.length() > 0) {
            result.add(current.toString());
            current.setLength(0);
        }
    }

    static String stripQuotes(String value) {
        if (value == null || value.length() < 2) return value == null ? "" : value;
        char first = value.charAt(0);
        char last = value.charAt(value.length() - 1);
        return (first == '\'' || first == '"') && first == last
                ? value.substring(1, value.length() - 1) : value;
    }

    static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }

    /** Executable basename of a segment list's first invocation, or empty. */
    static String firstExecutable(String command) {
        List<Segment> segments = segments(command);
        return segments.isEmpty() ? "" : segments.get(0).executable();
    }
}
