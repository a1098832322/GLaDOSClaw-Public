package com.zl.ai.gladosclaw.execution;

import java.util.Locale;
import com.fasterxml.jackson.annotation.JsonCreator;

/** Path mapping policy. AUTO is the only supported policy in the first release. */
public enum WslWorkingDirectoryMode {
    AUTO;

    @JsonCreator
    public static WslWorkingDirectoryMode parse(Object value) {
        if (value instanceof WslWorkingDirectoryMode mode) return mode;
        String text = value == null ? "" : String.valueOf(value).trim();
        if (text.isEmpty()) return AUTO;
        try {
            return valueOf(text.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("wslWorkingDirectoryMode 目前只支持 AUTO");
        }
    }
}
