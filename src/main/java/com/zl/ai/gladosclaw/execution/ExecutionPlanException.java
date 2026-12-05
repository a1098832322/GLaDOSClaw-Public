package com.zl.ai.gladosclaw.execution;

/** Deterministic, user-visible failure while creating an execution plan. */
public final class ExecutionPlanException extends Exception {
    private final String code;

    public ExecutionPlanException(String code, String message) {
        super(message);
        this.code = code == null || code.isBlank() ? "BACKEND_START_FAILED" : code;
    }

    public String code() { return code; }
}
