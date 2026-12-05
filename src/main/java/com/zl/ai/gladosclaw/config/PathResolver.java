package com.zl.ai.gladosclaw.config;

import java.nio.file.Path;
import java.nio.file.Paths;

/** Shared expansion for the user-home shorthand used by configuration paths. */
public final class PathResolver {
    private PathResolver() {
    }

    public static String expandHome(String value) {
        if (value == null || value.isEmpty()) return value;
        if (value.equals("~")) return System.getProperty("user.home");
        if (value.startsWith("~/") || value.startsWith("~\\")) {
            return Paths.get(System.getProperty("user.home"), value.substring(2)).toString();
        }
        return value;
    }

    public static Path expandHomePath(String value) {
        return Paths.get(expandHome(value));
    }
}
