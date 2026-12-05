package com.zl.ai.gladosclaw.webtools;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ToolsConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PrivateNetworkPolicyTest {

    @TempDir
    Path tempDir;

    private Config config() {
        return new Config();
    }

    private PrivateNetworkPolicy policy(Config config, AtomicInteger saverCalls) {
        return new PrivateNetworkPolicy(config, () -> {
            if (saverCalls != null) {
                saverCalls.incrementAndGet();
            }
        }, new PrivateNetworkAudit(tempDir));
    }

    @Test
    void metadataAddressesAreHardBlocked() {
        PrivateNetworkPolicy policy = policy(config(), null);

        for (String url : new String[]{
                "http://169.254.169.254/latest/meta-data/",
                "http://100.100.100.200/",
                "http://[fd00:ec2::254]/",
                "http://metadata.google.internal/latest"}) {
            PrivateNetworkPolicy.Assessment assessment = policy.assess(url);
            assertEquals(PrivateNetworkPolicy.Decision.BLOCKED, assessment.decision(), url);
            assertTrue(assessment.detail().contains("元数据"), url);
        }
    }

    @Test
    void metadataUrlDetectionIsLiteralOnlyAndNullSafe() {
        for (String url : new String[]{
                "http://169.254.169.254/latest/meta-data/",
                "http://100.100.100.200/",
                "http://[fd00:ec2::254]/",
                "https://metadata.google.internal/latest"}) {
            assertTrue(PrivateNetworkPolicy.isMetadataUrl(url), url);
        }
        assertFalse(PrivateNetworkPolicy.isMetadataUrl("https://8.8.8.8/"));
        assertFalse(PrivateNetworkPolicy.isMetadataUrl("https://api.example.com/"));
        assertFalse(PrivateNetworkPolicy.isMetadataUrl(null));
        assertFalse(PrivateNetworkPolicy.isMetadataUrl(""));
    }

    @Test
    void loopbackNeedsConfirmation() {
        PrivateNetworkPolicy policy = policy(config(), null);
        PrivateNetworkPolicy.Assessment assessment = policy.assess("http://127.0.0.1:8080/api");
        assertEquals(PrivateNetworkPolicy.Decision.NEEDS_CONFIRMATION, assessment.decision());
        assertEquals(PrivateNetworkPolicy.AddressType.LOOPBACK, assessment.type());
        assertEquals("127.0.0.1:8080", assessment.hostPort());
        assertTrue(assessment.displayAddress().contains("127.0.0.1"));
        assertFalse(assessment.addresses().isEmpty());
    }

    @Test
    void privateAddressNeedsConfirmation() {
        PrivateNetworkPolicy policy = policy(config(), null);
        PrivateNetworkPolicy.Assessment assessment = policy.assess("http://192.168.1.5/");
        assertEquals(PrivateNetworkPolicy.Decision.NEEDS_CONFIRMATION, assessment.decision());
        assertEquals(PrivateNetworkPolicy.AddressType.PRIVATE, assessment.type());
    }

    @Test
    void cgnatAndLinkLocalAreClassified() {
        PrivateNetworkPolicy policy = policy(config(), null);
        assertEquals(PrivateNetworkPolicy.AddressType.CGNAT,
                policy.assess("http://100.64.0.1/").type());
        assertEquals(PrivateNetworkPolicy.AddressType.LINK_LOCAL,
                policy.assess("http://169.254.1.1/").type());
    }

    @Test
    void publicAddressIsAllowed() {
        PrivateNetworkPolicy policy = policy(config(), null);
        // 字面量公网 IP，无需 DNS
        PrivateNetworkPolicy.Assessment assessment = policy.assess("https://8.8.8.8/");
        assertEquals(PrivateNetworkPolicy.Decision.ALLOW, assessment.decision());
        assertEquals(PrivateNetworkPolicy.AddressType.PUBLIC, assessment.type());
    }

    @Test
    void exactHostPortWhitelistAllows() {
        Config config = config();
        ToolsConfig.PrivateNetworkConfig privateConfig =
                config.getTools().getWeb().getAllowPrivateNetwork();
        privateConfig.setEnabled(true);
        privateConfig.setHosts(java.util.List.of("127.0.0.1:8080"));

        PrivateNetworkPolicy policy = policy(config, null);
        PrivateNetworkPolicy.Assessment assessment = policy.assess("http://127.0.0.1:8080/api");
        assertEquals(PrivateNetworkPolicy.Decision.ALLOW, assessment.decision());
        assertEquals(PrivateNetworkPolicy.AddressType.LOOPBACK, assessment.type());
        assertTrue(assessment.detail().contains("白名单"));
    }

    @Test
    void whitelistIsIgnoredWhenDisabled() {
        Config config = config();
        ToolsConfig.PrivateNetworkConfig privateConfig =
                config.getTools().getWeb().getAllowPrivateNetwork();
        privateConfig.setEnabled(false);
        privateConfig.setHosts(java.util.List.of("127.0.0.1:8080"));

        PrivateNetworkPolicy policy = policy(config, null);
        assertEquals(PrivateNetworkPolicy.Decision.NEEDS_CONFIRMATION,
                policy.assess("http://127.0.0.1:8080/api").decision());
    }

    @Test
    void cidrWhitelistAllows() {
        Config config = config();
        ToolsConfig.PrivateNetworkConfig privateConfig =
                config.getTools().getWeb().getAllowPrivateNetwork();
        privateConfig.setEnabled(true);
        privateConfig.setCidrs(java.util.List.of("10.0.2.0/24"));

        PrivateNetworkPolicy policy = policy(config, null);
        assertEquals(PrivateNetworkPolicy.Decision.ALLOW,
                policy.assess("http://10.0.2.3/").decision());
        assertEquals(PrivateNetworkPolicy.Decision.NEEDS_CONFIRMATION,
                policy.assess("http://10.0.3.3/").decision());
    }

    @Test
    void confirmAlwaysPersistsExactHostPortAndAudits() {
        Config config = config();
        AtomicInteger saves = new AtomicInteger();
        PrivateNetworkPolicy policy = policy(config, saves);
        PrivateNetworkPolicy.Assessment assessment = policy.assess("http://127.0.0.1:8080/api");

        policy.confirm(assessment, "my-descriptor", true, true);

        ToolsConfig.PrivateNetworkConfig privateConfig =
                config.getTools().getWeb().getAllowPrivateNetwork();
        assertTrue(privateConfig.isEnabled());
        assertTrue(privateConfig.getHosts().contains("127.0.0.1:8080"));
        assertEquals(1, saves.get());

        assertEquals(PrivateNetworkPolicy.Decision.ALLOW,
                policy.assess("http://127.0.0.1:8080/api").decision());

        var events = new PrivateNetworkAudit(tempDir).readRecent(10);
        assertTrue(events.stream().anyMatch(event -> "CONFIRM".equals(event.get("type"))));
        assertTrue(events.stream().anyMatch(event -> Boolean.TRUE.equals(event.get("aiGenerated"))));
    }

    @Test
    void confirmOnceDoesNotPersist() {
        Config config = config();
        AtomicInteger saves = new AtomicInteger();
        PrivateNetworkPolicy policy = policy(config, saves);
        PrivateNetworkPolicy.Assessment assessment = policy.assess("http://127.0.0.1:8080/api");

        policy.confirm(assessment, "my-descriptor", false, false);

        assertFalse(config.getTools().getWeb().getAllowPrivateNetwork().isEnabled());
        assertTrue(config.getTools().getWeb().getAllowPrivateNetwork().getHosts().isEmpty());
        assertEquals(0, saves.get());
    }

    @Test
    void revokeRemovesHostAndAudits() {
        Config config = config();
        ToolsConfig.PrivateNetworkConfig privateConfig =
                config.getTools().getWeb().getAllowPrivateNetwork();
        privateConfig.setEnabled(true);
        privateConfig.setHosts(new java.util.ArrayList<>(java.util.List.of("127.0.0.1:8080")));
        AtomicInteger saves = new AtomicInteger();
        PrivateNetworkPolicy policy = policy(config, saves);

        policy.revoke("127.0.0.1:8080");

        assertTrue(privateConfig.getHosts().isEmpty());
        assertEquals(1, saves.get());
        assertTrue(new PrivateNetworkAudit(tempDir).readRecent(10).stream()
                .anyMatch(event -> "REVOKE".equals(event.get("type"))));
    }

    @Test
    void externalFetchRejectsUserinfoAndPrivateTargets() {
        PrivateNetworkPolicy policy = policy(config(), null);

        PrivateNetworkPolicy.Assessment userinfo =
                policy.assessExternalFetchTarget("https://user:pass@example.com/");
        assertEquals(PrivateNetworkPolicy.Decision.BLOCKED, userinfo.decision());
        assertTrue(userinfo.detail().contains("用户名"));

        PrivateNetworkPolicy.Assessment loopback =
                policy.assessExternalFetchTarget("http://127.0.0.1/private");
        assertEquals(PrivateNetworkPolicy.Decision.BLOCKED, loopback.decision());
        assertTrue(loopback.detail().contains("公网"));

        PrivateNetworkPolicy.Assessment metadata =
                policy.assessExternalFetchTarget("http://169.254.169.254/");
        assertEquals(PrivateNetworkPolicy.Decision.BLOCKED, metadata.decision());
        assertTrue(metadata.detail().contains("元数据"));
    }

    @Test
    void externalFetchAllowsPrivateWhenConfiguredButStillBlocksMetadata() {
        Config config = config();
        config.getTools().getWeb().getFetch().setAllowOnlyPublicUrls(false);
        PrivateNetworkPolicy policy = policy(config, null);

        assertEquals(PrivateNetworkPolicy.Decision.ALLOW,
                policy.assessExternalFetchTarget("http://192.168.1.5/").decision());
        assertEquals(PrivateNetworkPolicy.Decision.BLOCKED,
                policy.assessExternalFetchTarget("http://169.254.169.254/").decision());
    }

    @Test
    void externalFetchAllowsPublicHostnameWithoutDns() {
        PrivateNetworkPolicy policy = policy(config(), null);
        PrivateNetworkPolicy.Assessment assessment =
                policy.assessExternalFetchTarget("https://example.com/docs");
        assertEquals(PrivateNetworkPolicy.Decision.ALLOW, assessment.decision());
        assertEquals(PrivateNetworkPolicy.AddressType.UNKNOWN, assessment.type());
    }

    @Test
    void obviousPrivateHostDetectionIsDnsFree() {
        assertTrue(PrivateNetworkPolicy.isObviousPrivateHost("127.0.0.1"));
        assertTrue(PrivateNetworkPolicy.isObviousPrivateHost("192.168.1.1"));
        assertTrue(PrivateNetworkPolicy.isObviousPrivateHost("localhost"));
        assertTrue(PrivateNetworkPolicy.isObviousPrivateHost("metadata.google.internal"));
        assertFalse(PrivateNetworkPolicy.isObviousPrivateHost("example.com"));
        assertFalse(PrivateNetworkPolicy.isObviousPrivateHost("8.8.8.8"));
    }
}
