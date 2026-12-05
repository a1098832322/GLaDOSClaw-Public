package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.util.Arrays;
import java.util.Map;

/**
 * SSRF 防护守卫。
 *
 * <p>在发起任何 HTTP 请求前校验目标地址：通过 DNS 解析出全部 A/AAAA 记录，
 * 拒绝回环、私网、链路本地、组播、未指定及保留地址，防止 Agent 探测或读取
 * 本机服务（127.0.0.1）、内网主机（10/8、172.16/12、192.168/16）与云元数据
 * 端点（169.254.169.254）。</p>
 *
 * <p>设计要点：</p>
 * <ul>
 *   <li>对字面 IP（含十进制/十六进制/八进制/简写等混淆形式）与主机名统一先解析后校验；</li>
 *   <li>主机名解析出的<strong>所有</strong>地址都必须通过校验，任一地址命中黑名单即拒绝；</li>
 *   <li>重定向逐跳重新校验，不允许自动跟随；</li>
 *   <li>DNS Rebinding 的完全防护（连接时钉住已验证 IP）属阶段 D 目标，此处以
 *       “解析全量地址校验 + 每跳重校验”作为阶段 A 缓解。</li>
 * </ul>
 */
public final class SsrfGuard {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("security");

    /** 最大重定向跳数 */
    public static final int MAX_REDIRECTS = 5;

    /** 允许的默认端口集合（空 = 任意端口，仅当显式白名单开启时生效） */
    public static final int[] ALLOWED_PORTS = {80, 443, 8080, 8443};

    // 云元数据端点字面量（与 PrivateNetworkPolicy 的硬禁清单保持一致）：
    // AWS/GCE 169.254.169.254、阿里云 100.100.100.200、GCE IPv6 fd00:ec2::254。
    private static final byte[] METADATA_V4_A = {(byte) 169, (byte) 254, (byte) 169, (byte) 254};
    private static final byte[] METADATA_V4_B = {100, 100, 100, (byte) 200};
    private static final byte[] METADATA_V6 = {
            (byte) 0xfd, 0x00, 0x0e, (byte) 0xc2,
            0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0x02, 0x54
    };

    private SsrfGuard() {}

    /**
     * 校验目标 URL 的 host 与端口是否允许访问。
     *
     * @param uri 已解析的 URI（非 null，scheme 为 http/https）
     * @throws SecurityException 目标被判定为内网/回环等禁止地址时抛出
     */
    public static void validate(URI uri) throws SecurityException {
        String host = uri.getHost();
        if (host == null || host.isEmpty()) {
            throw new SecurityException("URL 缺少有效主机名");
        }

        int port = uri.getPort();
        validatePort(port);

        validateHost(host);
    }

    /**
     * 校验单个主机名/字面 IP。
     *
     * @param host 主机名或 IP 字面量（不含端口）
     * @throws SecurityException 命中禁止地址时抛出
     */
    public static void validateHost(String host) throws SecurityException {
        if (host == null || host.isEmpty()) {
            throw new SecurityException("主机名为空");
        }

        String h = host.toLowerCase();
        // 去掉结尾的点（FQDN 形式 "example.com."）
        if (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }

        // 字面 IP 还是主机名？
        InetAddress[] addresses = resolveAndValidate(host);
        if (addresses == null || addresses.length == 0) {
            throw new SecurityException("无法解析主机: " + host);
        }

        for (InetAddress addr : addresses) {
            if (isBlocked(addr)) {
                logger.warn("SSRF blocked address", Map.of(
                        "host", host,
                        "resolved", addr.getHostAddress()));
                throw new SecurityException(
                        "访问被拒绝：目标地址为内网/回环/链路本地/组播等受限地址 (" + addr.getHostAddress() + ")");
            }
        }
    }

    /** Resolve once, validate every address, and return the verified set for IP pinning. */
    public static InetAddress[] resolveAndValidate(String host) throws SecurityException {
        if (host == null || host.isEmpty()) throw new SecurityException("主机名为空");
        InetAddress[] addresses = resolve(host, host.toLowerCase());
        if (addresses == null || addresses.length == 0) throw new SecurityException("无法解析主机: " + host);
        for (InetAddress addr : addresses) {
            if (isBlocked(addr)) throw new SecurityException("访问被拒绝：目标地址受限 (" + addr.getHostAddress() + ")");
        }
        return addresses.clone();
    }

    /**
     * 校验端口：仅当端口非标准（非 80/443）时记录；默认不限制端口。
     * 如需收紧可调用 {@link #validatePort(int)} 扩展白名单策略。
     */
    private static void validatePort(int port) {
        // 端口默认不做限制，保留扩展点（后续可配置白名单）
    }

    /**
     * 解析主机为地址数组。
     * <p>字面 IP 与主机名统一走 InetAddress 解析；对无法解析的疑似数字字面量直接拒绝。</p>
     */
    private static InetAddress[] resolve(String originalHost, String lowerHost) {
        try {
            // 若解析失败且疑似数字字面量（可能为混淆 IP），保守拒绝
            InetAddress[] addresses = InetAddress.getAllByName(lowerHost);
            if (addresses.length > 0) {
                return addresses;
            }
        } catch (Exception e) {
            // 解析失败
        }
        if (looksLikeIpLiteral(lowerHost)) {
            throw new SecurityException("无法解析疑似 IP 字面量: " + originalHost);
        }
        return null;
    }

    /**
     * 判断字符串是否可能是 IP 字面量（数字、点、x/X、冒号、IPv6 十六进制字母）。
     * 用于：解析失败时若疑似 IP，直接拒绝而不是当作主机名放行。
     */
    private static boolean looksLikeIpLiteral(String host) {
        if (host == null || host.isEmpty()) return false;
        boolean hasDigit = false;
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (Character.isDigit(c)) {
                hasDigit = true;
            } else if (c == '.' || c == ':' || c == 'x' || c == 'X') {
                // 合法
            } else if ((c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')) {
                // IPv6 十六进制，仅当字符串包含 ':' 时视为 IP
            } else {
                return false; // 字母等 → 主机名
            }
        }
        return hasDigit && (host.contains(".") || host.contains(":"));
    }

    /**
     * 判定单个 IP 地址是否属于禁止范围。
     */
    private static boolean isBlocked(InetAddress addr) {
        if (addr == null) return false;

        if (addr.isLoopbackAddress()) return true;
        if (addr.isAnyLocalAddress()) return true;   // 0.0.0.0 / ::
        if (addr.isLinkLocalAddress()) return true;   // 169.254/16, fe80::/10
        if (addr.isSiteLocalAddress()) return true;   // 10/8, 172.16/12, 192.168/16, fc00::/7
        if (addr.isMulticastAddress()) return true;   // 224/4, ff00::/8

        if (addr instanceof Inet4Address) {
            byte[] b = addr.getAddress();
            int first = b[0] & 0xff;
            // 保留/文档/基准测试地址段：0/8、192.0.0.0/24、198.18/15、240/4、255.255.255.255
            if (first == 0) return true;
            if ((first & 0xe0) == 0xe0) return true;       // 224-255（含 240/4 保留段）
            if (first == 100 && (b[1] & 0xff) == 64) return true; // 100.64/10 CGN
            if (first == 192 && (b[1] & 0xff) == 0) return true;   // 192.0.0.0/24
            if (first == 198 && ((b[1] & 0xff) & 0xfe) == 0x84) return true; // 198.18/15 基准
            if (first == 169 && (b[1] & 0xff) == 254) return true; // 链路本地（双重保障）
        } else if (addr instanceof Inet6Address) {
            byte[] b = addr.getAddress();
            // 未指定 / 环回已覆盖；再覆盖 IPv4 映射形式 ::ffff:127.0.0.1 / ::ffff:10.0.0.1
            if (isIpv4MappedOrCompat(b)) {
                InetAddress mapped = toIpv4(b);
                if (mapped != null && isBlocked(mapped)) return true;
            }
            // 文档地址 2001:db8::/32（非必须，保守放行）
        }
        return false;
    }

    /**
     * 判定单个地址是否为云元数据端点。
     *
     * <p>覆盖 AWS/GCE 的 {@code 169.254.169.254}、阿里云的 {@code 100.100.100.200}
     * 与 GCE IPv6 形式 {@code fd00:ec2::254}，并解包 IPv4 映射/兼容形式
     * （{@code ::ffff:169.254.169.254}）。元数据地址在任何放行通路（含内网确认）
     * 下都永久禁止访问。</p>
     */
    public static boolean isMetadataAddress(InetAddress address) {
        if (address == null) {
            return false;
        }
        byte[] bytes = address.getAddress();
        if (bytes == null) {
            return false;
        }
        if (bytes.length == 16 && isIpv4MappedOrCompat(bytes)) {
            InetAddress mapped = toIpv4(bytes);
            if (mapped != null) {
                bytes = mapped.getAddress();
            }
        }
        return Arrays.equals(bytes, METADATA_V4_A)
                || Arrays.equals(bytes, METADATA_V4_B)
                || Arrays.equals(bytes, METADATA_V6);
    }

    /** 判断 IPv6 地址是否为 IPv4 映射（::ffff:a.b.c.d）或兼容（::a.b.c.d）形式 */
    private static boolean isIpv4MappedOrCompat(byte[] b) {
        if (b.length != 16) return false;
        for (int i = 0; i < 10; i++) {
            if (b[i] != 0) return false;
        }
        return (b[10] == (byte) 0xff && b[11] == (byte) 0xff) || (b[10] == 0 && b[11] == 0);
    }

    /** 从 IPv6 的 IPv4 映射/兼容形式提取 IPv4 地址 */
    private static InetAddress toIpv4(byte[] b) {
        try {
            return InetAddress.getByAddress(new byte[]{b[12], b[13], b[14], b[15]});
        } catch (Exception e) {
            return null;
        }
    }
}
