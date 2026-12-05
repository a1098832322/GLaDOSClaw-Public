package com.zl.ai.gladosclaw.execution;

import java.util.Locale;
import com.fasterxml.jackson.annotation.JsonCreator;

/** User-facing command execution policy. Executable paths are never accepted here. */
public enum ExecBackend {
    AUTO, WSL, POWERSHELL, CMD;

    @JsonCreator
    public static ExecBackend parse(Object value) {
        if (value instanceof ExecBackend backend) return backend;
        String text = value == null ? "" : String.valueOf(value).trim();
        if (text.isEmpty()) return AUTO;
        try {
            return valueOf(text.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("execBackend 必须是 AUTO、WSL、POWERSHELL 或 CMD");
        }
    }

    public String wireValue() { return name().toLowerCase(Locale.ROOT); }
}
