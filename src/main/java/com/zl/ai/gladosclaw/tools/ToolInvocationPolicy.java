package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.security.SandboxInvocationPolicy;
import com.zl.ai.gladosclaw.security.SandboxMode;
import java.util.Set;

/** Immutable per-execution capability policy. */
public record ToolInvocationPolicy(
        Set<String> allowedTools,
        Set<String> deniedTools,
        boolean networkAllowed,
        boolean processAllowed,
        SandboxInvocationPolicy sandboxPolicy) {
    public ToolInvocationPolicy {
        allowedTools = allowedTools == null ? Set.of() : Set.copyOf(allowedTools);
        deniedTools = deniedTools == null ? Set.of() : Set.copyOf(deniedTools);
        if (sandboxPolicy == null) {
            sandboxPolicy = new SandboxInvocationPolicy(SandboxMode.DANGER_FULL_ACCESS,
                    java.nio.file.Path.of(System.getProperty("user.dir")), networkAllowed, "", false);
        }
    }

    public ToolInvocationPolicy(Set<String> allowedTools, Set<String> deniedTools,
                                boolean networkAllowed, boolean processAllowed) {
        this(allowedTools, deniedTools, networkAllowed, processAllowed, null);
    }

    public static ToolInvocationPolicy permissive() {
        return new ToolInvocationPolicy(Set.of(), Set.of(), true, true, null);
    }
}
