package com.zl.ai.gladosclaw.tools;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExecToolEnvironmentTest {

    @Test
    void keepsRuntimeEssentialsAndDropsCredentialLikeVariables() {
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("PATH", "/usr/bin");
        environment.put("HOME", "/tmp/home");
        environment.put("LANG", "zh_CN.UTF-8");
        environment.put("WSL_DISTRO_NAME", "Ubuntu");
        environment.put("OPENAI_API_KEY", "secret");
        environment.put("CUSTOM_SECRET_VALUE", "secret");
        environment.put("RANDOM_PRIVATE_VALUE", "should-not-cross");

        ExecTool.restrictExecutionEnvironment(environment);

        assertEquals("/usr/bin", environment.get("PATH"));
        assertEquals("/tmp/home", environment.get("HOME"));
        assertEquals("zh_CN.UTF-8", environment.get("LANG"));
        assertEquals("Ubuntu", environment.get("WSL_DISTRO_NAME"));
        assertFalse(environment.containsKey("OPENAI_API_KEY"));
        assertFalse(environment.containsKey("CUSTOM_SECRET_VALUE"));
        assertFalse(environment.containsKey("RANDOM_PRIVATE_VALUE"));
    }

    @Test
    void allowsGladosRuntimeIdentifiersButNeverCredentialNames() {
        assertTrue(ExecTool.isAllowedExecutionEnvironmentKey("GLADOS_OPERATION_ID"));
        assertTrue(ExecTool.isAllowedExecutionEnvironmentKey("NVM_BIN"));
        assertTrue(ExecTool.isAllowedExecutionEnvironmentKey("LC_ALL"));
        assertFalse(ExecTool.isAllowedExecutionEnvironmentKey("GLADOS_API_TOKEN"));
        assertFalse(ExecTool.isAllowedExecutionEnvironmentKey("AWS_SECRET_ACCESS_KEY"));
    }
}
