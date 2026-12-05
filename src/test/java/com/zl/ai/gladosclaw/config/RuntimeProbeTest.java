package com.zl.ai.gladosclaw.config;

import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class RuntimeProbeTest {
    @Test
    void drainsAndBoundsLargeOutput() {
        RuntimeProbe.Result result = RuntimeProbe.run(command("large"), 1800);
        assertEquals(RuntimeProbe.Status.SUCCESS, result.status());
        assertEquals(16 * 1024, result.output().length());
    }

    @Test
    void timesOutAndReportsUnavailableProgram() {
        assertEquals(RuntimeProbe.Status.TIMEOUT, RuntimeProbe.run(command("sleep"), 100).status());
        assertEquals(RuntimeProbe.Status.UNAVAILABLE,
                RuntimeProbe.run(List.of("/missing/glados-probe-executable"), 100).status());
    }

    @Test
    void reportsNonzeroExitAsFailure() {
        assertEquals(RuntimeProbe.Status.FAILED, RuntimeProbe.run(command("fail"), 1800).status());
    }

    @Test
    void decodesUtf16AndUtf8Output() {
        assertEquals("Ubuntu\nDebian", RuntimeProbe.decode("Ubuntu\nDebian".getBytes(StandardCharsets.UTF_16LE)));
        assertEquals("Python 3.12", RuntimeProbe.decode("Python 3.12".getBytes(StandardCharsets.UTF_8)));
    }

    private static List<String> command(String mode) {
        String binary = System.getProperty("os.name", "").toLowerCase().startsWith("windows") ? "java.exe" : "java";
        return List.of(Path.of(System.getProperty("java.home"), "bin", binary).toString(),
                "-cp", System.getProperty("java.class.path"), RuntimeProbeTest.class.getName(), mode);
    }

    public static void main(String[] args) throws Exception {
        if ("sleep".equals(args[0])) Thread.sleep(5000);
        else if ("fail".equals(args[0])) System.exit(3);
        else System.out.print("x".repeat(100_000));
    }
}
