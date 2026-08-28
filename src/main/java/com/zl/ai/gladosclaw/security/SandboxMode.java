package com.zl.ai.gladosclaw.security;

/** File-system enforcement modes for an external process invocation. */
public enum SandboxMode {
    READ_ONLY,
    WORKSPACE_WRITE,
    DANGER_FULL_ACCESS
}
