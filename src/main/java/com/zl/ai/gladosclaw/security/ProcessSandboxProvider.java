package com.zl.ai.gladosclaw.security;

/** Platform boundary for confining a child process before it is spawned. */
public interface ProcessSandboxProvider {
    boolean isAvailable(SandboxMode mode);

    ConfinedCommand confine(String[] argv, SandboxInvocationPolicy policy)
            throws SandboxUnavailableException;

    record ConfinedCommand(String[] argv, Enforcement enforcement, String provider) {
        public ConfinedCommand {
            if (argv == null || argv.length == 0) throw new IllegalArgumentException("argv must not be empty");
            enforcement = enforcement == null ? Enforcement.PARTIAL : enforcement;
            provider = provider == null ? "unknown" : provider;
        }
    }

    enum Enforcement { FULL, PARTIAL }
}
