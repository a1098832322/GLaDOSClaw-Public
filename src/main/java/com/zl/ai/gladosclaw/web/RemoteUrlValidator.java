package com.zl.ai.gladosclaw.web;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;

/** Validates server-side download targets before a network connection is opened. */
public final class RemoteUrlValidator {

    private RemoteUrlValidator() {}

    public static URI requirePublicHttps(String value) throws IOException {
        final URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new IOException("无效的远程地址", e);
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getHost().isBlank()
                || uri.getUserInfo() != null) {
            throw new IOException("远程地址必须是无凭据的 HTTPS URL");
        }
        rejectNonPublicHost(uri.getHost());
        return uri;
    }

    public static URI requireSameHttpsOrigin(String baseUrl, String candidateUrl) throws IOException {
        URI base = requirePublicHttps(baseUrl);
        URI candidate = requirePublicHttps(candidateUrl);
        if (!sameOrigin(base, candidate)) {
            throw new IOException("下载地址必须与技能市场使用相同的 HTTPS 来源");
        }
        return candidate;
    }

    /**
     * 放开式校验：仅要求 http/https、无用户凭据、主机可解析。
     * 不做内网/公网限制，用于用户明确配置的自定义市场注册表同步。
     */
    public static URI requireResolvableUrl(String value) throws IOException {
        final URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new IOException("无效的远程地址", e);
        }
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                || uri.getHost() == null || uri.getHost().isBlank()
                || uri.getUserInfo() != null) {
            throw new IOException("远程地址必须是 http/https URL 且不含用户凭据");
        }
        return uri;
    }

    /**
     * 同源校验（放开版）：允许 http/https 与内网地址，但下载地址仍必须与
     * 市场地址使用相同的来源（scheme/host/port），避免下载被诱导到其他主机。
     */
    public static URI requireSameOrigin(String baseUrl, String candidateUrl) throws IOException {
        URI base = requireResolvableUrl(baseUrl);
        URI candidate = requireResolvableUrl(candidateUrl);
        if (!sameOrigin(base, candidate)) {
            throw new IOException("下载地址必须与技能市场使用相同的来源");
        }
        return candidate;
    }

    private static boolean sameOrigin(URI left, URI right) {
        return left.getScheme().equalsIgnoreCase(right.getScheme())
                && left.getHost().equalsIgnoreCase(right.getHost())
                && effectivePort(left) == effectivePort(right);
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) return uri.getPort();
        // 未显式写端口时按 scheme 取默认端口，否则 HTTP 地址会被误判为 443。
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static void rejectNonPublicHost(String host) throws IOException {
        try {
            InetAddress[] addresses = InetAddress.getAllByName(host);
            if (addresses.length == 0) throw new IOException("远程地址无法解析");
            for (InetAddress address : addresses) {
                if (isNonPublic(address)) {
                    throw new IOException("远程地址不能指向本机、内网或链路本地地址");
                }
            }
        } catch (UnknownHostException e) {
            throw new IOException("远程地址无法解析", e);
        }
    }

    private static boolean isNonPublic(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            int first = Byte.toUnsignedInt(bytes[0]);
            int second = Byte.toUnsignedInt(bytes[1]);
            return first == 0 || first == 10 || first == 127
                    || (first == 100 && second >= 64 && second <= 127)
                    || (first == 169 && second == 254)
                    || (first == 172 && second >= 16 && second <= 31)
                    || (first == 192 && second == 168);
        }
        // IPv6 unique-local addresses (fc00::/7) are private but are not
        // consistently reported by isSiteLocalAddress across JDK versions.
        return bytes.length == 16 && (Byte.toUnsignedInt(bytes[0]) & 0xfe) == 0xfc;
    }
}
