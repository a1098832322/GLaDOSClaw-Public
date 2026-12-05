package com.zl.ai.gladosclaw.memory;

/** Trust classification assigned by the write path, never parsed from content. */
public enum MemoryOrigin {
    OWNER,
    AGENT,
    UNTRUSTED,
    SYSTEM
}
