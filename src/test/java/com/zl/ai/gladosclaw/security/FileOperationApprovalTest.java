package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.runtime.WorkspaceContext;
import com.zl.ai.gladosclaw.tools.ReadFileTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class FileOperationApprovalTest {
    @TempDir
    Path workspace;

    @Test
    void hostAccessibleSelectionAllowsMainAgentToReadOutsideItsWorkspace() throws Exception {
        Path outside = Files.createTempFile(workspace.getParent(), "glados-host-read-", ".txt");
        Files.writeString(outside, "outside content");
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setFileAccess(AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE);

        ReadFileTool tool = new ReadFileTool(new SecurityGuard(workspace.toString(), config));
        tool.setExecutionWorkspace(workspace.toString());

        assertEquals("outside content", tool.execute(Map.of("path", outside.toString())));
    }

    @Test
    void workspaceOnlySelectionStillRejectsOutsideReadWithoutAnApprovalChannel() throws Exception {
        Path outside = Files.createTempFile(workspace.getParent(), "glados-workspace-read-", ".txt");
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setFileAccess(AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY);

        ReadFileTool tool = new ReadFileTool(new SecurityGuard(workspace.toString(), config));
        tool.setExecutionWorkspace(workspace.toString());

        assertThrows(SecurityException.class, () -> tool.execute(Map.of("path", outside.toString())));
    }

    @Test
    void childTaskWorkspaceRemainsAConcreteBoundary() throws Exception {
        // SubagentManager 对隔离子任务同时做两件事：executor.setExecutionWorkspace(worktree)
        // 和 WorkspaceContext.set(worktree)（线程绑定）。只模拟前者不足以复现真实隔离边界——
        // 这正是本次要修的 bug 的另一面：仅凭 executionWorkspace 字段分不清"会话切换"和
        // "子任务隔离"，必须用线程绑定的 WorkspaceContext 作为信号。
        Path childWorkspace = Files.createDirectory(workspace.resolve("child-task"));
        Path outsideChild = Files.createFile(workspace.resolve("parent-only.txt"));
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setFileAccess(AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE);

        ReadFileTool tool = new ReadFileTool(new SecurityGuard(workspace.toString(), config));
        tool.setExecutionWorkspace(childWorkspace.toString());
        WorkspaceContext.set(childWorkspace.toString());
        try {
            assertThrows(SecurityException.class, () -> tool.execute(Map.of("path", outsideChild.toString())));
        } finally {
            WorkspaceContext.clear();
        }
    }

    @Test
    void switchingToACustomSessionWorkspaceStillAllowsReadingTheDefaultWorkspace() throws Exception {
        // desktop 用户把会话工作空间切到另一个目录后，默认工作空间（guard 构造时绑定、
        // 进程生命周期内不变）下的文件（例如 memory.md/user.md）必须仍被判定为在工作空间
        // 内，而不是被当成"外部访问"触发审批。这不是子任务隔离，所以不绑定 WorkspaceContext。
        Path customWorkspace = Files.createTempDirectory(workspace.getParent(), "glados-custom-session-ws-");
        Path defaultWorkspaceFile = Files.createFile(workspace.resolve("memory.md"));
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setFileAccess(AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY);

        ReadFileTool tool = new ReadFileTool(new SecurityGuard(workspace.toString(), config));
        tool.setExecutionWorkspace(customWorkspace.toString());

        assertEquals("", tool.execute(Map.of("path", defaultWorkspaceFile.toString())));
    }

    @Test
    void switchingToACustomSessionWorkspaceAllowsReadingFilesInsideIt() throws Exception {
        Path customWorkspace = Files.createTempDirectory(workspace.getParent(), "glados-custom-session-ws-");
        Path customWorkspaceFile = Files.createFile(customWorkspace.resolve("notes.txt"));
        Files.writeString(customWorkspaceFile, "custom workspace content");
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setFileAccess(AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY);

        ReadFileTool tool = new ReadFileTool(new SecurityGuard(workspace.toString(), config));
        tool.setExecutionWorkspace(customWorkspace.toString());

        assertEquals("custom workspace content", tool.execute(Map.of("path", customWorkspaceFile.toString())));
    }
}
