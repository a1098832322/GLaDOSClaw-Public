package com.zl.ai.gladosclaw.agent.context;

import com.zl.ai.gladosclaw.tools.ExecTool;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import com.zl.ai.gladosclaw.config.ShellEnvironmentDetector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class ExecutionEnvironmentSectionTest {
    @TempDir Path root;

    @Test
    void reflectsConfiguredRuntimeChangesAndDoesNotInventAnExecTool() throws Exception {
        ToolRegistry tools = new ToolRegistry();
        SectionContext context = new SectionContext(null, root.toString(), 1000,
                tools, null, null, null, "", "", "", "");
        var section = new ExecutionEnvironmentSection();
        assertEquals("", section.build(context));
        ExecTool exec = new ExecTool(root.toString());
        tools.register(exec);
        Path node = Files.createFile(root.resolve("node"));
        node.toFile().setExecutable(true);
        exec.setNodeExecutablePath(node.toString());
        assertTrue(section.build(context).contains(node.toString()));
        assertTrue(section.build(context).contains("不代表当前使用或支持切换"));
        exec.setNodeExecutablePath(root.resolve("missing").toString());
        assertTrue(section.build(context).contains("Node.js: 不可用"));
    }

    @Test
    void reportsDetectedBackendsAsInformationalAndHandlesProbeFailures() {
        ToolRegistry tools = new ToolRegistry();
        tools.register(new ExecTool(root.toString()));
        SectionContext context = new SectionContext(null, root.toString(), 1000,
                tools, null, null, null, "", "", "", "");
        var section = new ExecutionEnvironmentSection(() -> List.of(
                new ShellEnvironmentDetector.Backend("git-bash", true, "", "", "", List.of(), "", "", 0, Map.of()),
                new ShellEnvironmentDetector.Backend("wsl", false, "", "", "", List.of(), "", "", 0, Map.of())));
        String result = section.build(context);
        assertTrue(result.contains("git-bash 可用"));
        assertTrue(result.contains("wsl 不可用"));
        assertTrue(result.contains("不代表当前使用或支持切换"));
        assertTrue(new ExecutionEnvironmentSection(() -> { throw new IllegalStateException(); })
                .build(context).contains("探测不可用"));
    }
}
