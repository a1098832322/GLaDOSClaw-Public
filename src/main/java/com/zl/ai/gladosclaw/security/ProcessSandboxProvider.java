package com.zl.ai.gladosclaw.security;

import java.util.List;

/** Platform boundary for confining a child process before it is spawned. */
public interface ProcessSandboxProvider {
    /**
     * Whether a backend can confine the given mode. Retained for callers that
     * only need a presence check; the authoritative boundary is
     * {@link #capabilities(SandboxMode)}.
     */
    boolean isAvailable(SandboxMode mode);

    /**
     * The concrete capability matrix this backend can enforce for the given
     * mode. Must never overstate: each {@code true} needs a tested behaviour,
     * and every gap must be listed in {@code knownGaps} (§4.0).
     */
    default SandboxCapabilities capabilities(SandboxMode mode) {
        if (!isAvailable(mode)) {
            return new SandboxCapabilities(false, SandboxCapabilities.ReadConfined.NONE,
                    false, false, false, Enforcement.NONE, backendName(),
                    List.of("no system sandbox backend for this platform"));
        }
        // Conservative default for providers that only override confine().
        return new SandboxCapabilities(true, SandboxCapabilities.ReadConfined.NONE,
                false, false, false, Enforcement.PARTIAL, backendName(),
                List.of("capability matrix not declared by this provider"));
    }

    ConfinedCommand confine(String[] argv, SandboxInvocationPolicy policy)
            throws SandboxUnavailableException;

    default String backendName() { return "none"; }

    record ConfinedCommand(String[] argv, Enforcement enforcement, String provider) {
        public ConfinedCommand {
            if (argv == null || argv.length == 0) throw new IllegalArgumentException("argv must not be empty");
            enforcement = enforcement == null ? Enforcement.PARTIAL : enforcement;
            provider = provider == null ? "unknown" : provider;
        }
    }

    enum Enforcement { FULL, PARTIAL, NONE }
}
