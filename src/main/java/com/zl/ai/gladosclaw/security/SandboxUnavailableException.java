package com.zl.ai.gladosclaw.security;

/** Raised when a restricted process cannot be confined by a system backend. */
public class SandboxUnavailableException extends Exception {
    public SandboxUnavailableException(String message) {
        super(message);
    }

    public SandboxUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
