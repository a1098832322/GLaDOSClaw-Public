package com.zl.ai.gladosclaw.tools;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ToolInvocationAuthorizerTest {
    @Test
    void appliesPerInvocationAllowListAndProcessPolicy() {
        ToolInvocationAuthorizer authorizer = new ToolInvocationAuthorizer();
        ToolInvocationPolicy policy = new ToolInvocationPolicy(Set.of("read_file"), Set.of(), true, false);

        assertEquals(ToolAuthorizationDecision.Decision.ALLOW,
                authorizer.authorize("read_file", Map.of(), policy).decision());
        assertEquals(ToolAuthorizationDecision.Decision.DENY,
                authorizer.authorize("exec", Map.of(), policy).decision());
        assertEquals(ToolAuthorizationDecision.Decision.DENY,
                authorizer.authorize("write_file", Map.of(), policy).decision());
    }
}
