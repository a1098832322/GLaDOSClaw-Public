package com.zl.ai.gladosclaw.webtools;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PrivateNetworkPolicyExposureTest {

    @Test
    void externalModelIsReportedWithExternalNote() {
        Config config = new Config();
        config.getAgent().setProvider("openai");
        config.getAgent().setModel("gpt-4o");
        config.getProviders().addProvider("openai",
                new ProvidersConfig.ProviderConfig("https://api.openai.com/v1"));

        PrivateNetworkPolicy.ModelExposure exposure =
                PrivateNetworkPolicy.describeCurrentModel(config);

        assertEquals("gpt-4o", exposure.name());
        assertEquals("openai", exposure.provider());
        assertTrue(exposure.external());
        assertTrue(exposure.note().contains("外部服务"), exposure.note());
        assertTrue(exposure.note().contains("gpt-4o"), exposure.note());
        assertTrue(exposure.note().contains("将被发送到该服务商"), exposure.note());
    }

    @Test
    void localProviderNameIsReportedAsInternal() {
        Config config = new Config();
        config.getAgent().setProvider("ollama");
        config.getAgent().setModel("qwen2.5");

        PrivateNetworkPolicy.ModelExposure exposure =
                PrivateNetworkPolicy.describeCurrentModel(config);

        assertFalse(exposure.external());
        assertTrue(exposure.note().contains("内网部署"), exposure.note());
        assertTrue(exposure.note().contains("数据不出网"), exposure.note());
    }

    @Test
    void privateApiBaseIsReportedAsInternal() {
        Config config = new Config();
        config.getAgent().setProvider("corp-gateway");
        config.getAgent().setModel("corp-model");
        config.getProviders().addProvider("corp-gateway",
                new ProvidersConfig.ProviderConfig("http://192.168.1.9:8000/v1"));

        PrivateNetworkPolicy.ModelExposure exposure =
                PrivateNetworkPolicy.describeCurrentModel(config);

        assertFalse(exposure.external());
        assertTrue(exposure.note().contains("数据不出网"), exposure.note());
    }

    @Test
    void loopbackApiBaseIsReportedAsInternal() {
        Config config = new Config();
        config.getAgent().setProvider("my-gateway");
        config.getAgent().setModel("local-model");
        config.getProviders().addProvider("my-gateway",
                new ProvidersConfig.ProviderConfig("http://localhost:11434/v1"));

        assertFalse(PrivateNetworkPolicy.describeCurrentModel(config).external());
    }

    @Test
    void responseToExternalModelDefaultsTrueAndCanBeDisabled() {
        Config config = new Config();
        PrivateNetworkPolicy policy = new PrivateNetworkPolicy(config, null, null);

        assertTrue(policy.allowResponseToExternalModel());

        config.getTools().getWeb().getAllowPrivateNetwork()
                .setAllowResponseToExternalModel(false);
        assertFalse(policy.allowResponseToExternalModel());
    }

    @Test
    void assessDescriptorPicksMostRestrictivePollTarget() {
        Config config = new Config();
        PrivateNetworkPolicy policy = new PrivateNetworkPolicy(config, null, null);

        IntegrationDescriptor descriptor = new IntegrationDescriptor();
        IntegrationDescriptor.RequestSpec main = new IntegrationDescriptor.RequestSpec();
        main.setBaseUrl("https://1.1.1.1");
        descriptor.setRequest(main);
        IntegrationDescriptor.PollSpec poll = new IntegrationDescriptor.PollSpec();
        IntegrationDescriptor.RequestSpec pollRequest =
                new IntegrationDescriptor.RequestSpec();
        pollRequest.setBaseUrl("http://169.254.169.254");
        poll.setRequest(pollRequest);
        descriptor.setPoll(poll);

        PrivateNetworkPolicy.Assessment assessment = policy.assessDescriptor(descriptor);

        assertEquals(PrivateNetworkPolicy.Decision.BLOCKED, assessment.decision());
        assertTrue(assessment.detail().contains("元数据"), assessment.detail());
        assertTrue(policy.isPrivateEndpoint(descriptor));
    }

    @Test
    void privateMainTargetNeedsConfirmation() {
        Config config = new Config();
        PrivateNetworkPolicy policy = new PrivateNetworkPolicy(config, null, null);

        IntegrationDescriptor descriptor = new IntegrationDescriptor();
        IntegrationDescriptor.RequestSpec main = new IntegrationDescriptor.RequestSpec();
        main.setBaseUrl("http://192.168.1.50:8080");
        descriptor.setRequest(main);

        assertEquals(PrivateNetworkPolicy.Decision.NEEDS_CONFIRMATION,
                policy.assessDescriptor(descriptor).decision());
        assertTrue(policy.isPrivateEndpoint(descriptor));
    }

    @Test
    void publicTargetIsNotPrivateEndpoint() {
        Config config = new Config();
        PrivateNetworkPolicy policy = new PrivateNetworkPolicy(config, null, null);

        IntegrationDescriptor descriptor = new IntegrationDescriptor();
        IntegrationDescriptor.RequestSpec main = new IntegrationDescriptor.RequestSpec();
        main.setBaseUrl("https://1.1.1.1");
        descriptor.setRequest(main);

        assertFalse(policy.isPrivateEndpoint(descriptor));
    }

    @Test
    void whitelistedPrivateTargetRemainsPrivateEndpoint() {
        Config config = new Config();
        PrivateNetworkPolicy policy = org.mockito.Mockito.spy(
                new PrivateNetworkPolicy(config, null, null));

        IntegrationDescriptor descriptor = new IntegrationDescriptor();
        IntegrationDescriptor.RequestSpec main = new IntegrationDescriptor.RequestSpec();
        main.setBaseUrl("http://nas.example.test:8080");
        descriptor.setRequest(main);

        // 白名单命中的内网地址：结论 ALLOW，但地址类型仍是 PRIVATE。
        PrivateNetworkPolicy.Assessment allowedPrivate = new PrivateNetworkPolicy.Assessment(
                "nas.example.test", 8080, "nas.example.test:8080",
                PrivateNetworkPolicy.AddressType.PRIVATE,
                PrivateNetworkPolicy.Decision.ALLOW,
                "10.0.0.5:8080", "命中内网白名单", java.util.List.of());
        org.mockito.Mockito.doReturn(allowedPrivate).when(policy)
                .assess("http://nas.example.test:8080");

        assertTrue(policy.isPrivateEndpoint(descriptor));
    }

    @Test
    void malformedTargetFailsClosedWithoutThrowing() {
        Config config = new Config();
        PrivateNetworkPolicy policy = new PrivateNetworkPolicy(config, null, null);

        IntegrationDescriptor descriptor = new IntegrationDescriptor();
        IntegrationDescriptor.RequestSpec main = new IntegrationDescriptor.RequestSpec();
        main.setBaseUrl("not a url");
        descriptor.setRequest(main);

        assertDoesNotThrow(() -> policy.isPrivateEndpoint(descriptor));
        assertTrue(policy.isPrivateEndpoint(descriptor));
    }
}
