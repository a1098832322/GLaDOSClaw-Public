package com.zl.ai.gladosclaw.tools;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ExecToolCapabilityDescriptorTest {

    @Test
    void preservesNetworkSchemesPortsAndAllTargets() {
        assertEquals(java.util.List.of("http://example.com:80", "https://example.com:443",
                        "https://[2001:db8::1]:8443"),
                ExecTool.networkTargets("curl http://EXAMPLE.com/a https://example.com/b https://[2001:DB8::1]:8443"));
    }

    @Test
    void ignoresShellOperatorsInsideQuotedArguments() {
        assertFalse(ExecTool.containsShellComposition("printf '%s' 'a && b | c > d'"));
        assertTrue(ExecTool.containsShellComposition("printf ok && printf done"));
        assertTrue(ExecTool.containsShellComposition("find . -exec echo {} \\;"));
        assertTrue(ExecTool.containsShellComposition("echo \"$(whoami)\""));
        assertTrue(ExecTool.containsShellComposition("echo \"`whoami`\""));
        assertTrue(ExecTool.containsShellComposition("echo \"a'$(whoami)\""));
        assertTrue(ExecTool.containsShellComposition("echo '$(whoami)'"));
    }

    @Test
    void projectInputsAndReferencedScriptsAreBoundToTheCapabilityDigest() throws Exception {
        Path project = Files.createTempDirectory("exec-capability-");
        Path script = project.resolve("build.sh");
        Files.writeString(script, "echo one\n");
        Files.writeString(project.resolve("package.json"), "{\"scripts\":{\"test\":\"echo one\"}}\n");
        Files.writeString(project.resolve("pom.xml"), "<project><version>1</version></project>\n");

        String before = ExecTool.scriptHash("sh build.sh", project.toString());
        assertFalse(before.isBlank());
        Files.writeString(project.resolve("package.json"), "{\"scripts\":{\"test\":\"echo two\"}}\n");
        String after = ExecTool.scriptHash("sh build.sh", project.toString());
        assertNotEquals(before, after);
    }
}
