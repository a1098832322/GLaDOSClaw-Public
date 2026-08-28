package com.zl.ai.gladosclaw.extension;

/** Common health projection for Plugin, MCP and Skill capabilities. */
public record ExtensionHealth(Status status, String message, long checkedAt) {
    public enum Status { UNKNOWN, HEALTHY, DEGRADED, FAILED, STOPPED }

    public static ExtensionHealth unknown() {
        return new ExtensionHealth(Status.UNKNOWN, "not checked", System.currentTimeMillis());
    }

    public static ExtensionHealth healthy(String message) {
        return new ExtensionHealth(Status.HEALTHY, message, System.currentTimeMillis());
    }

    public static ExtensionHealth failed(String message) {
        return new ExtensionHealth(Status.FAILED, message, System.currentTimeMillis());
    }

    public static ExtensionHealth stopped() {
        return new ExtensionHealth(Status.STOPPED, "stopped", System.currentTimeMillis());
    }
}
