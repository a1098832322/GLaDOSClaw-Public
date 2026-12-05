package com.zl.ai.gladosclaw.security;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Set;

/**
 * 系统维护（AI 主动检查/梦境/进化）的最小权限边界（DR-11）。
 *
 * <p>服务端为一次维护任务预定义允许的能力范围：可读的工作区路径、可写的维护产物
 * 路径、允许的工具。敏感凭据、任意 Shell、宿主提权、其他项目与额外外发一律不授予。
 * 范围内的操作自动执行、不打扰用户审批；越界操作由服务端直接拒绝并审计
 * {@code BLOCKED_POLICY}，不弹窗、不等待交互、不静默降级为完整访问。</p>
 */
public record MaintenanceScope(
        String name,
        Set<String> allowedToolIds,
        List<String> allowedWritePathPrefixes,
        boolean allowRead,
        boolean allowWrite) {

    public MaintenanceScope {
        name = name == null || name.isBlank() ? "maintenance" : name.trim();
        allowedToolIds = allowedToolIds == null ? Set.of() : Set.copyOf(allowedToolIds);
        allowedWritePathPrefixes = allowedWritePathPrefixes == null
                ? List.of() : List.copyOf(allowedWritePathPrefixes);
    }

    /** 判定一个结构化操作是否在维护范围内。 */
    public boolean allows(OperationDescriptor operation) {
        if (operation == null) return false;
        // 硬拒绝、越界、进程执行、网络、外部副作用一律不授予
        if (operation.hardDeny()) return false;
        if (!operation.withinWorkspace()) return false;
        if (operation.operationKind() == OperationDescriptor.OperationKind.PROCESS_EXECUTION) return false;
        if (!operation.networkTargets().isEmpty()) return false;
        if (operation.externalSideEffect()) return false;
        if (operation.delete()) return false;
        // 若声明了工具白名单则必须命中
        if (!allowedToolIds.isEmpty() && !allowedToolIds.contains(operation.toolId())) return false;
        if (operation.write()) {
            return allowWrite && writePathsAllowed(operation.canonicalPaths());
        }
        return allowRead;
    }

    private boolean writePathsAllowed(List<String> paths) {
        if (paths == null || paths.isEmpty()) return false;
        for (String path : paths) {
            if (path == null || path.isBlank()) return false;
            boolean allowed = allowedWritePathPrefixes.stream().anyMatch(prefix -> isWithinPath(path, prefix));
            if (!allowed) return false;
        }
        return true;
    }

    /** Uses path components, not string prefixes, and resolves existing symlinks. */
    private boolean isWithinPath(String candidateText, String allowedText) {
        if (allowedText == null || allowedText.isBlank()) return false;
        try {
            Path candidate = canonicalPath(Paths.get(candidateText));
            Path allowed = canonicalPath(Paths.get(allowedText));
            if (Files.exists(allowed) && !Files.isDirectory(allowed)) return candidate.equals(allowed);
            return candidate.equals(allowed) || candidate.startsWith(allowed);
        } catch (Exception ignored) {
            return false;
        }
    }

    private Path canonicalPath(Path path) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        if (Files.exists(absolute)) return absolute.toRealPath();
        Path parent = absolute.getParent();
        while (parent != null && !Files.exists(parent)) parent = parent.getParent();
        if (parent == null) return absolute;
        Path realParent = parent.toRealPath();
        Path relative = parent.relativize(absolute);
        return realParent.resolve(relative).normalize();
    }

    /**
     * AI 主动检查/进化默认维护范围：工作区内读取 + 指定维护产物写入，禁止 Shell/网络/越界。
     * 梦境/进化内部直接调用服务、不经文件工具，天然不触发审批；本范围用于主动检查的
     * 模型调用链，越界工具调用由策略层自动拒绝。
     */
    public static MaintenanceScope systemMaintenance(String name, String workspace) {
        String root = workspace == null ? "" : workspace;
        return new MaintenanceScope(
                name,
                Set.of("read_file", "write_file", "edit_file", "list_dir", "view_image"),
                List.of(root + "/memory", root + "/evolution", root + "/DREAMS.md",
                        root + "/MEMORY.md", root + "/SOUL.md", root + "/USER.md", root + "/PROFILE.md"),
                true,
                true);
    }
}
