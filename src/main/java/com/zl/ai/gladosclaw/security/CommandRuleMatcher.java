package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig.CommandRule;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig.RuleMatchType;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Matches a shell command against the user-visible command approval rules.
 *
 * <p>Rules are the only way a command is forced into approval regardless of
 * mode (U-04). The single rule action is {@code REQUIRE_APPROVAL} — this is not
 * a blacklist and it never hard-denies (§7.1). Multiple hits are merged into one
 * approval explanation, and there is deliberately no "allow all" rule that can
 * override another rule (§7.2).</p>
 *
 * <p>Matching is shell-aware (§7.3): every invocation inside a compound command,
 * pipe, subshell, command substitution or inline interpreter script is examined
 * individually. A rule on {@code sudo} therefore still matches
 * {@code echo ok && sudo rm -rf /}, and a rule on {@code rm} still matches
 * {@code bash -c "rm -rf build"}.</p>
 */
public final class CommandRuleMatcher {

    /** Regex rules are capped so a user-supplied pattern cannot stall a decision. */
    public static final int MAX_PATTERN_LENGTH = 256;
    /** Bounded match budget for one regex rule. */
    static final long REGEX_MATCH_BUDGET_NANOS = 10_000_000L;

    private CommandRuleMatcher() { }

    /** One rule hit, carrying the evidence shown on the approval card. */
    public record RuleHit(String ruleId, String ruleName, String reasonCode,
                          String matchedText, String executable) {
        public RuleHit {
            ruleId = ruleId == null ? "" : ruleId;
            ruleName = ruleName == null ? "" : ruleName;
            reasonCode = reasonCode == null ? "RULE_MATCH" : reasonCode;
            matchedText = matchedText == null ? "" : matchedText;
            executable = executable == null ? "" : executable;
        }
    }

    /** Matches all enabled rules; the result has no precedence ordering (§7.2). */
    public static List<RuleHit> match(String command, List<CommandRule> rules) {
        List<RuleHit> hits = new ArrayList<>();
        if (command == null || command.isBlank() || rules == null || rules.isEmpty()) return hits;
        List<ShellCommandParser.Segment> segments = ShellCommandParser.segments(command);
        // An unparseable command still gets the whole-string treatment so a rule
        // cannot be evaded by breaking the tokenizer.
        String whole = command.trim();
        for (CommandRule rule : rules) {
            if (rule == null || !rule.enabled() || rule.pattern().isBlank()) continue;
            RuleHit hit = matchRule(rule, segments, whole);
            if (hit != null) hits.add(hit);
        }
        return hits;
    }

    private static RuleHit matchRule(CommandRule rule,
                                     List<ShellCommandParser.Segment> segments,
                                     String whole) {
        return rule.matchType() == RuleMatchType.REGEX
                ? matchRegex(rule, segments, whole)
                : matchExecutable(rule, segments, whole);
    }

    /**
     * Program-name / command-structure matching. A pattern matches when it equals
     * the invocation's executable, or when it appears as a leading token sequence
     * of the invocation's argument list ({@code "rm -rf"} matches
     * {@code rm -rf build}).
     */
    private static RuleHit matchExecutable(CommandRule rule,
                                           List<ShellCommandParser.Segment> segments,
                                           String whole) {
        List<String> patternTokens = ShellCommandParser.tokenize(rule.pattern());
        if (patternTokens.isEmpty()) return null;
        String patternHead = normalizeToken(patternTokens.get(0));
        for (ShellCommandParser.Segment segment : segments) {
            for (String executable : segment.executableCandidates()) {
                if (!executableMatches(patternHead, executable)) continue;
                if (patternTokens.size() == 1) {
                    return new RuleHit(rule.id(), rule.name(), "RULE_MATCH", segment.raw(), executable);
                }
                if (leadingTokensMatch(patternTokens, segment.argv())) {
                    return new RuleHit(rule.id(), rule.name(), "RULE_MATCH", segment.raw(), executable);
                }
            }
        }
        return null;
    }

    /**
     * Program-name match with version/variant suffixes.
     *
     * <p>{@code mkfs} must still fire for {@code mkfs.ext4}, and {@code python}
     * for {@code python3}, while {@code rm} must not fire for {@code rmdir}.
     * A suffix therefore only extends a match when it starts with a dot or a
     * digit.</p>
     */
    private static boolean executableMatches(String patternHead, String executable) {
        if (patternHead.isEmpty() || executable.isEmpty()) return false;
        if (executable.equals(patternHead)) return true;
        if (!executable.startsWith(patternHead)) return false;
        char next = executable.charAt(patternHead.length());
        return next == '.' || Character.isDigit(next);
    }

    private static boolean leadingTokensMatch(List<String> patternTokens, List<String> argv) {
        if (argv.size() < patternTokens.size()) return false;
        for (int i = 0; i < patternTokens.size(); i++) {
            String expected = normalizeToken(patternTokens.get(i));
            String actual = normalizeToken(argv.get(i));
            if (!expected.equals(actual)) return false;
        }
        return true;
    }

    private static String normalizeToken(String token) {
        String value = ShellCommandParser.stripQuotes(token);
        int slash = Math.max(value.lastIndexOf('/'), value.lastIndexOf('\\'));
        return ShellCommandParser.lower(slash >= 0 ? value.substring(slash + 1) : value);
    }

    /** Optional regex compatibility for legacy lists, with a hard complexity budget. */
    private static RuleHit matchRegex(CommandRule rule,
                                      List<ShellCommandParser.Segment> segments,
                                      String whole) {
        String pattern = rule.pattern();
        if (pattern.length() > MAX_PATTERN_LENGTH) return null;
        Pattern compiled;
        try {
            compiled = Pattern.compile(pattern, Pattern.CASE_INSENSITIVE);
        } catch (PatternSyntaxException invalid) {
            return null;
        }
        for (ShellCommandParser.Segment segment : segments) {
            if (regexMatchesWithinBudget(compiled, segment.raw())) {
                return new RuleHit(rule.id(), rule.name(), "RULE_MATCH", segment.raw(), segment.executable());
            }
        }
        // Fall back to the whole command so a rule spanning separators still fires.
        if (regexMatchesWithinBudget(compiled, whole)) {
            return new RuleHit(rule.id(), rule.name(), "RULE_MATCH", whole, "");
        }
        return null;
    }

    private static boolean regexMatchesWithinBudget(Pattern pattern, String value) {
        if (value == null || value.isEmpty()) return false;
        long started = System.nanoTime();
        java.util.regex.Matcher matcher = pattern.matcher(value);
        boolean found = matcher.find();
        return found && System.nanoTime() - started <= REGEX_MATCH_BUDGET_NANOS;
    }

    /**
     * Local-only "test match" used by the settings page (§7.2): it analyses the
     * input, never executes anything and never calls a model.
     */
    public static List<RuleHit> preview(String command, List<CommandRule> rules) {
        return match(command, rules);
    }

    /** Human-readable one-line explanation of the merged hits. */
    public static String describe(List<RuleHit> hits) {
        if (hits == null || hits.isEmpty()) return "";
        List<String> names = new ArrayList<>();
        for (RuleHit hit : hits) {
            String label = hit.ruleName().isBlank() ? hit.ruleId() : hit.ruleName();
            if (!label.isBlank() && !names.contains(label)) names.add(label);
        }
        return String.join("、", names);
    }

    /** True when the command contains an inline interpreter script (§4.2 / §7.3). */
    public static boolean containsInlineInterpreter(String command) {
        return !CommandRiskClassifier.inlineInterpreterExecutables(command).isEmpty();
    }

    static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }
}
