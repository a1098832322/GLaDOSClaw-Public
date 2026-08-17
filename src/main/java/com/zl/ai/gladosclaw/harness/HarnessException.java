package com.zl.ai.gladosclaw.harness;

/**
 * Harness 执行异常。
 */
public class HarnessException extends Exception {
    public HarnessException(String message) { super(message); }
    public HarnessException(String message, Throwable cause) { super(message, cause); }
}
