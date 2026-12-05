package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.config.PathResolver;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * 双根工作空间归属判定。
 *
 * <p>desktop 模式下用户可以在会话里切换工作空间目录，但审批判定链路里长期只认
 * 进程启动时的默认工作空间这一个根。这里把"默认工作空间"和"会话当前选择的工作
 * 空间"两个根都纳入判定，命中任一个就算在工作空间内——逻辑上对应
 * {@link com.zl.ai.gladosclaw.web.LocalFileAccessPolicy#allowedWorkspaceRoots} 已经验证过的
 * 双根思路，这里把它搬到审批链路复用。</p>
 */
public final class WorkspaceScope {

    private WorkspaceScope() {}

    /**
     * 候选真实路径是否落在默认工作空间或会话工作空间任一根之内。
     *
     * @param defaultWorkspace 进程默认工作空间（可能为 null/blank）
     * @param sessionWorkspace 会话当前选择的工作空间（可能为 null/blank）
     * @param candidateReal    候选路径（建议已解析为真实绝对路径；本方法会再次规范化容错）
     * @return 两个根都为空时返回 true（沿用 {@code ToolOperationCapabilityResolver.withinWorkspace}
     *         对 null/blank workspace 的既有语义）；否则命中任一根即为 true
     */
    public static boolean withinAnyRoot(String defaultWorkspace, String sessionWorkspace, Path candidateReal) {
        if (candidateReal == null) return true;
        List<Path> roots = realRoots(defaultWorkspace, sessionWorkspace);
        if (roots.isEmpty()) return true;
        Path candidate = candidateReal.toAbsolutePath().normalize();
        for (Path root : roots) {
            if (candidate.startsWith(root)) return true;
        }
        return false;
    }

    /**
     * 两个根（默认工作空间、会话工作空间）解析出的真实路径列表，去重；
     * 目录不存在或解析失败时跳过该根而不是报错——范围判定退化为更严格而不是更宽松。
     */
    private static List<Path> realRoots(String defaultWorkspace, String sessionWorkspace) {
        List<Path> roots = new ArrayList<>();
        addRealRoot(roots, defaultWorkspace);
        addRealRoot(roots, sessionWorkspace);
        return roots;
    }

    private static void addRealRoot(List<Path> roots, String raw) {
        if (raw == null || raw.isBlank()) return;
        try {
            Path path = Paths.get(PathResolver.expandHome(raw)).toAbsolutePath().normalize();
            if (!Files.isDirectory(path)) return;
            Path real = path.toRealPath();
            if (!roots.contains(real)) roots.add(real);
        } catch (IOException | RuntimeException ignored) {
            // 单个根不可用不影响其余根。
        }
    }
}
