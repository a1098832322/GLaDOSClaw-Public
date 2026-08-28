package com.zl.ai.gladosclaw.collaboration;

/** Resolves and validates the provider/model binding requested by a collaboration role. */
@FunctionalInterface
public interface RoleModelResolver {
    RoleModelBinding resolve(AgentRole role, RoleModelBinding fallback);
}
