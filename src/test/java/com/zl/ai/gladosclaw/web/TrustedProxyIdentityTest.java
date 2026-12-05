package com.zl.ai.gladosclaw.web;

import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** FR-TM-R01：受信代理身份解析（CIDR 信任、伪造拒绝、映射 fail-closed）。 */
class TrustedProxyIdentityTest {

    @Test
    void disabledWhenNoTrustedProxiesConfigured() {
        Config config = new Config();
        HttpExchange exchange = exchangeWithRemote("10.0.0.1", "X-Auth-Request-User", "alice");
        assertTrue(TrustedProxyIdentity.resolve(config, exchange).isEmpty());
    }

    @Test
    void identityFromTrustedProxyIsTrustedAndMapsToEnabledUser() {
        Config config = configWithProxyUser("10.0.0.0/8", "alice");
        HttpExchange exchange = exchangeWithRemote("10.1.2.3", "X-Auth-Request-User", "alice");
        Optional<TrustedProxyIdentity.Resolved> resolved = TrustedProxyIdentity.resolve(config, exchange);
        assertTrue(resolved.isPresent());
        assertTrue(resolved.get().mapped());
        assertEquals("alice", resolved.get().username());
    }

    @Test
    void sameHeaderFromUntrustedSourceIsIgnored() {
        Config config = configWithProxyUser("10.0.0.0/8", "alice");
        HttpExchange exchange = exchangeWithRemote("192.168.1.50", "X-Auth-Request-User", "alice");
        // 非受信来源：不信任该头，也不 fail——走密码登录
        assertTrue(TrustedProxyIdentity.resolve(config, exchange).isEmpty());
    }

    @Test
    void unknownOrDisabledIdentityFailsClosed() {
        Config config = configWithProxyUser("127.0.0.1", "alice");
        HttpExchange unknown = exchangeWithRemote("127.0.0.1", "X-Auth-Request-User", "eve");
        var resolvedUnknown = TrustedProxyIdentity.resolve(config, unknown);
        assertTrue(resolvedUnknown.isPresent());
        assertFalse(resolvedUnknown.get().mapped(), "映射不到启用用户必须 fail-closed");

        config.getTeam().getUser("alice").setEnabled(false);
        HttpExchange disabled = exchangeWithRemote("127.0.0.1", "X-Auth-Request-User", "alice");
        var resolvedDisabled = TrustedProxyIdentity.resolve(config, disabled);
        assertFalse(resolvedDisabled.get().mapped(), "禁用用户必须 fail-closed");
    }

    @Test
    void missingHeaderFromTrustedProxyFailsClosed() {
        Config config = configWithProxyUser("127.0.0.1", "alice");
        HttpExchange exchange = exchangeWithRemote("127.0.0.1", "X-Auth-Request-User", null);
        var resolved = TrustedProxyIdentity.resolve(config, exchange);
        assertTrue(resolved.isPresent());
        assertFalse(resolved.get().mapped());
    }

    @Test
    void cidrMatchingSupportsPrefixBoundaries() {
        List<String> cidr = List.of("192.168.0.0/16");
        assertTrue(TrustedProxyIdentity.isTrustedProxy(cidr, "192.168.255.254"));
        assertFalse(TrustedProxyIdentity.isTrustedProxy(cidr, "192.169.0.1"));
        assertFalse(TrustedProxyIdentity.isTrustedProxy(List.of("bad-cidr/99"), "192.168.0.1"));
    }

    private Config configWithProxyUser(String proxy, String username) {
        Config config = new Config();
        config.getGateway().setTrustedProxies(List.of(proxy));
        config.getTeam().setEnabled(true);
        if (username != null) {
            com.zl.ai.gladosclaw.config.TeamConfig.TeamUser user = new com.zl.ai.gladosclaw.config.TeamConfig.TeamUser();
            user.setEnabled(true);
            config.getTeam().getUsers().put(username, user);
        }
        return config;
    }

    private HttpExchange exchangeWithRemote(String remote, String headerName, String headerValue) {
        try {
            com.sun.net.httpserver.Headers headers = new com.sun.net.httpserver.Headers();
            if (headerName != null && headerValue != null) headers.set(headerName, headerValue);
            HttpExchange exchange = org.mockito.Mockito.mock(HttpExchange.class);
            org.mockito.Mockito.when(exchange.getRemoteAddress())
                    .thenReturn(new InetSocketAddress(java.net.InetAddress.getByName(remote), 44444));
            org.mockito.Mockito.when(exchange.getRequestHeaders()).thenReturn(headers);
            return exchange;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
