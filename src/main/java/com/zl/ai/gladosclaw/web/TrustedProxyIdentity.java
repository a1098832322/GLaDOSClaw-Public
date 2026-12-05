package com.zl.ai.gladosclaw.web;

import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Optional;

/**
 * 受信代理身份解析（FR-TM-R01）。
 *
 * <p>只有当请求来自配置的受信代理地址（IP/IPv4 CIDR）且携带非空身份头时，
 * 身份才被采信；客户端直连伪造身份头一律忽略（返回 empty）。
 * 身份映射不到启用的团队用户时返回 present=false 且标记失败原因，
 * 由调用方 fail-closed（不回退到按头信任）。</p>
 */
public final class TrustedProxyIdentity {

    public record Resolved(String username, boolean mapped) {}

    private TrustedProxyIdentity() {}

    /**
     * 尝试从受信代理解析身份。
     *
     * @return empty：请求未携带可信身份（非受信来源或功能未配置），调用方走密码登录；
     *         present(mapped=true)：可信身份已映射到启用用户；
     *         present(mapped=false)：可信来源但映射失败（fail-closed，拒绝登录）。
     */
    public static Optional<Resolved> resolve(Config config, HttpExchange exchange) {
        List<String> trustedProxies = config.getGateway().getTrustedProxies();
        if (trustedProxies == null || trustedProxies.isEmpty()) return Optional.empty();

        String remote = remoteAddress(exchange);
        if (!isTrustedProxy(trustedProxies, remote)) return Optional.empty();

        String headerName = config.getGateway().getTrustedIdentityHeader();
        if (headerName == null || headerName.isBlank()) return Optional.empty();
        String identity = exchange.getRequestHeaders().getFirst(headerName.trim());
        if (identity == null || identity.isBlank()) return Optional.of(new Resolved("", false));

        String username = identity.trim();
        var team = config.getTeam();
        if (team == null || !team.isEnabled() || team.getUsers() == null || team.getUsers().isEmpty()) {
            // 未配置团队用户映射：身份无法映射到启用用户 → fail-closed
            return Optional.of(new Resolved(username, false));
        }
        var user = team.getUser(username);
        if (user == null || !user.isEnabled()) {
            return Optional.of(new Resolved(username, false));
        }
        return Optional.of(new Resolved(username, true));
    }

    static String remoteAddress(HttpExchange exchange) {
        return exchange.getRemoteAddress() == null
                || exchange.getRemoteAddress().getAddress() == null
                ? "" : exchange.getRemoteAddress().getAddress().getHostAddress();
    }

    /** 精确 IP 或 IPv4 CIDR 匹配；不支持的模式按不匹配处理（保守）。 */
    static boolean isTrustedProxy(List<String> trustedProxies, String remote) {
        if (remote == null || remote.isBlank()) return false;
        for (String entry : trustedProxies) {
            if (entry == null || entry.isBlank()) continue;
            String value = entry.trim();
            if (value.contains("/")) {
                if (matchesCidr(value, remote)) return true;
            } else if (value.equals(remote)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesCidr(String cidr, String remote) {
        String[] parts = cidr.split("/", 2);
        try {
            byte[] network = InetAddress.getByName(parts[0]).getAddress();
            byte[] candidate = InetAddress.getByName(remote).getAddress();
            if (network.length != candidate.length) return false;
            int prefix = Integer.parseInt(parts[1]);
            if (prefix < 0 || prefix > network.length * 8) return false;
            int fullBytes = prefix / 8;
            int remainderBits = prefix % 8;
            for (int i = 0; i < fullBytes; i++) {
                if (network[i] != candidate[i]) return false;
            }
            if (remainderBits > 0) {
                int mask = 0xFF00 >> remainderBits;
                if ((network[fullBytes] & mask) != (candidate[fullBytes] & mask)) return false;
            }
            return true;
        } catch (UnknownHostException | NumberFormatException e) {
            return false;
        }
    }
}
