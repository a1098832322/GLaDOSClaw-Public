package com.zl.ai.gladosclaw.execution;

import java.util.Locale;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Validates and maps host Windows paths into the selected WSL distribution. */
public final class WslPathMapper {
    private static final Pattern DRIVE = Pattern.compile("^([A-Za-z]):[\\\\/](.*)$");
    private static final Pattern WSL_UNC = Pattern.compile("^\\\\\\\\(?:wsl\\$|wsl\\.localhost)\\\\([^\\\\/]+)(?:\\\\|/)?(.*)$",
            Pattern.CASE_INSENSITIVE);

    private WslPathMapper() { }

    public record Mapping(String original, String mapped, String workspaceOriginal,
                          String workspaceMapped, String mode) { }

    public static Mapping map(String original, String workspace, String distro)
            throws ExecutionPlanException {
        String source = original == null || original.isBlank() ? workspace : original;
        String root = workspace == null ? "" : workspace.trim();
        if (source == null || source.isBlank()) {
            throw new ExecutionPlanException("PATH_UNRESOLVABLE", "WSL 工作目录为空，无法映射");
        }
        String selected = distro == null ? "" : distro.trim();
        String mappedRoot = mapOne(root, selected, false);
        String mapped = mapOne(source.trim(), selected, false);
        validateHostSymlink(source.trim(), root);
        if (!mappedRoot.isBlank() && !isWithin(mapped, mappedRoot)) {
            throw new ExecutionPlanException("PATH_UNRESOLVABLE", "工作目录映射后超出工作空间范围");
        }
        return new Mapping(source.trim(), mapped, root, mappedRoot, "AUTO");
    }

    private static String mapOne(String value, String distro, boolean allowBlank)
            throws ExecutionPlanException {
        if (value == null || value.isBlank()) {
            if (allowBlank) return "";
            throw new ExecutionPlanException("PATH_UNRESOLVABLE", "路径为空");
        }
        String path = value.trim();
        Matcher unc = WSL_UNC.matcher(path);
        if (unc.matches()) {
            String uncDistro = unc.group(1);
            if (distro.isBlank() || !uncDistro.equalsIgnoreCase(distro)) {
                throw new ExecutionPlanException("UNSUPPORTED_UNC", "WSL UNC 路径指向非当前发行版");
            }
            return normalizeLinux("/" + unc.group(2));
        }
        if (path.startsWith("\\\\") || path.startsWith("//")) {
            throw new ExecutionPlanException("UNSUPPORTED_UNC", "普通 UNC 路径不支持映射到 WSL");
        }
        Matcher drive = DRIVE.matcher(path);
        if (!drive.matches()) {
            if (path.startsWith("/")) return normalizeLinux(path);
            throw new ExecutionPlanException("PATH_UNRESOLVABLE", "无法识别 Windows 工作目录: " + path);
        }
        String rest = drive.group(2).replace('\\', '/');
        return normalizeLinux("/mnt/" + drive.group(1).toLowerCase(Locale.ROOT) + "/" + rest);
    }

    private static String normalizeLinux(String value) {
        String source = value.replace('\\', '/').replaceAll("/{2,}", "/");
        StringBuilder result = new StringBuilder();
        for (String segment : source.split("/")) {
            if (segment.isBlank() || ".".equals(segment)) continue;
            if ("..".equals(segment)) {
                int slash = result.lastIndexOf("/");
                if (slash >= 0) result.delete(slash, result.length());
                continue;
            }
            result.append('/').append(segment);
        }
        return result.length() == 0 ? "/" : result.toString();
    }

    private static boolean isWithin(String path, String root) {
        String p = normalizeLinux(path);
        String r = normalizeLinux(root);
        return p.equals(r) || p.startsWith(r.endsWith("/") ? r : r + "/");
    }

    private static void validateHostSymlink(String source, String workspace) throws ExecutionPlanException {
        try {
            Path candidate = Path.of(source);
            Path root = Path.of(workspace);
            if (!Files.exists(candidate) || !Files.exists(root)) return;
            Path realCandidate = candidate.toRealPath();
            Path realRoot = root.toRealPath();
            if (!realCandidate.equals(realRoot) && !realCandidate.startsWith(realRoot)) {
                throw new ExecutionPlanException("INTEGRITY", "符号链接解析后超出工作空间范围");
            }
        } catch (ExecutionPlanException e) {
            throw e;
        } catch (java.io.IOException | RuntimeException ignored) {
            // Windows path syntax can be inspected only on Windows; the lexical
            // mapping checks above remain authoritative on other platforms/tests.
        }
    }
}
