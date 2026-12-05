package com.zl.ai.gladosclaw.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

class RuntimeEnvironmentDetectorTest {

    @TempDir
    Path tempDir;

    @Test
    void detectsExecutablesFromPath() throws Exception {
        Path bin = Files.createDirectories(tempDir.resolve("bin"));
        Path node = Files.createFile(bin.resolve("node"));
        Path python = Files.createFile(bin.resolve("python3"));
        node.toFile().setExecutable(true);
        python.toFile().setExecutable(true);

        Map<String, String> environment = new HashMap<>();
        environment.put("PATH", bin.toString());

        assertEquals(node.toAbsolutePath().normalize().toString(),
                RuntimeEnvironmentDetector.detectNode(environment, "Mac OS X").orElseThrow());
        assertEquals(python.toAbsolutePath().normalize().toString(),
                RuntimeEnvironmentDetector.detectPython(environment, "Mac OS X").orElseThrow());
    }

    @Test
    void resolvesExecutableFromConfiguredBinDirectory() throws Exception {
        Path bin = Files.createDirectories(tempDir.resolve(".venv/bin"));
        Path python = Files.createFile(bin.resolve("python3"));
        python.toFile().setExecutable(true);

        assertEquals(python.toAbsolutePath().normalize().toString(),
                RuntimeEnvironmentDetector.resolveConfiguredExecutable(bin.toString(), "python3", "python"));
    }

    @Test
    void resolvesExecutableFromEnvironmentRoot() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("virtual environment"));
        Path bin = Files.createDirectories(root.resolve("bin"));
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        Path python = Files.createFile(bin.resolve(windows ? "python3.exe" : "python3"));
        python.toFile().setExecutable(true);

        assertEquals(python.toAbsolutePath().normalize().toString(),
                RuntimeEnvironmentDetector.resolveConfiguredExecutable(root.toString(), "python3", "python"));
    }

    @Test
    void doesNotReplaceManuallyConfiguredValues() {
        AgentConfig config = new AgentConfig();
        config.setNodeExecutablePath("/custom/node");
        config.setPythonExecutablePath("/custom/python");

        RuntimeEnvironmentDetector.apply(config);

        assertEquals("/custom/node", config.getNodeExecutablePath());
        assertEquals("/custom/python", config.getPythonExecutablePath());
    }

    @Test
    void reportsProcessSandboxAvailabilityWithoutClaimingIsolation() {
        String diagnostic = RuntimeEnvironmentDetector.processSandboxDiagnostic();
        // R-S2 诚实性：文案可用时用中文「沙箱」，不可用时含英文 sandbox；两者均须出现，
        // 但绝不声称「完全隔离」。
        assertTrue(diagnostic.contains("沙箱") || diagnostic.contains("sandbox"),
                "诊断文案必须提及进程沙箱：" + diagnostic);
        assertFalse(diagnostic.contains("完全隔离"), "不得声称完全隔离：" + diagnostic);
        if (diagnostic.startsWith("WARNING:")) {
            System.err.println(diagnostic);
        }
    }
}
