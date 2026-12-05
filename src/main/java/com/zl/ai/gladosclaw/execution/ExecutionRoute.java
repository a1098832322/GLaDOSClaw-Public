package com.zl.ai.gladosclaw.execution;

/** Immutable routing result; an error route never contains executable argv. */
public record ExecutionRoute(String requestedBackend, ExecBackend selectedBackend, String distro,
                             String reason, String confidence, boolean requiresConfirmation,
                             String errorCode) {
    public boolean successful() { return errorCode == null || errorCode.isBlank(); }
}
