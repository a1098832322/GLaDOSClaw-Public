package com.zl.ai.gladosclaw.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
        assertTrue(diagnostic.contains("sandbox"));
        if (diagnostic.startsWith("WARNING:")) {
            System.err.println(diagnostic);
        }
    }
}
