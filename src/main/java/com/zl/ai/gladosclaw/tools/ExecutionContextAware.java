package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;

/** Receives the immutable context captured for a tool invocation. */
public interface ExecutionContextAware {
    void setExecutionContext(AgentExecutionContext context);

    default void clearExecutionContext() {
        setExecutionContext(null);
    }
}
