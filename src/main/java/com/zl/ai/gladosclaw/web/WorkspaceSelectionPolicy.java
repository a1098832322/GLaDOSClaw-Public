package com.zl.ai.gladosclaw.web;

import com.zl.ai.gladosclaw.config.PathResolver;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Locale;

/**
 * 校验新会话工作空间。工作空间必须是当前用户可写的真实目录，
 * 并避开操作系统的系统目录。
 */
public final class WorkspaceSelectionPolicy {
    private WorkspaceSelectionPolicy() {}

    public static String validate(String raw) throws IOException {
        if (raw == null || raw.isBlank()) return null;
        Path candidate = Paths.get(PathResolver.expandHome(raw)).toAbsolutePath().normalize();
        if (!Files.exists(candidate) || !Files.isDirectory(candidate)) {
            throw new IllegalArgumentException("工作空间必须是已存在的目录");
        }
        Path real = candidate.toRealPath();
        if (isSensitive(real)) throw new IllegalArgumentException("不能选择系统敏感目录");
        if (!Files.isReadable(real) || !Files.isWritable(real)) {
            throw new IllegalArgumentException("当前用户没有该目录的写权限");
        }
        return real.toString();
    }

    private static boolean isSensitive(Path path) {
        Path root = path.getRoot();
        if (root == null || path.equals(root)) return true;
        String value = path.toString();
        String lower = value.toLowerCase(Locale.ROOT);
        if (isWindows()) {
            String windowsPath = lower.replace('/', '\\');
            if (windowsPath.matches("^[a-z]:\\\\$")) return true;
            return windowsPath.matches("^[a-z]:\\\\(windows|program files(?: \\\\(x86\\\\))?|programdata)(?:\\\\.*)?$");
        }
        List<String> prefixes = List.of("/system", "/library", "/private", "/usr", "/bin", "/sbin", "/var", "/etc", "/dev", "/proc", "/sys", "/boot", "/root");
        for (String prefix : prefixes) {
            if (lower.equals(prefix) || lower.startsWith(prefix + "/")) return true;
        }
        return false;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }
}
