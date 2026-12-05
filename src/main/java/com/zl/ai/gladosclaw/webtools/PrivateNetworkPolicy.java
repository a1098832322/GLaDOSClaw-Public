package com.zl.ai.gladosclaw.webtools;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.config.ToolsConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 内网访问策略（需求 §10.4）。
 *
 * <p>判定顺序：</p>
 * <ol>
 *   <li>解析 host → IP（用于展示与钉扎）；</li>
 *   <li>命中云元数据硬禁地址 → 永久拒绝（任何配置/确认都无法放行）；</li>
 *   <li>命中白名单（精确 host:port 或手动配置的 CIDR）→ 放行；</li>
 *   <li>私网/回环/链路本地/CGNAT → 需要强确认；公网 → 直接放行。</li>
 * </ol>
 *
 * <p>白名单仅在 {@code managedPrivateNetwork.enabled=true} 时生效。</p>
 */
public class PrivateNetworkPolicy {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("webtools");

    private static final String METADATA_HOST = "metadata.google.internal";
    private static final byte[] METADATA_V4_A = {(byte) 169, (byte) 254, (byte) 169, (byte) 254};
    private static final byte[] METADATA_V4_B = {100, 100, 100, (byte) 200};
    private static final byte[] METADATA_V6 = {
            (byte) 0xfd, 0x00, 0x0e, (byte) 0xc2,
            0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0x02, 0x54
    };

    private static final Pattern IPV4_LITERAL = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");

    /** 地址类型。 */
    public enum AddressType {
        PUBLIC,
        PRIVATE,
        LOOPBACK,
        LINK_LOCAL,
        CGNAT,
        UNKNOWN
    }

    /** 策略结论。 */
    public enum Decision {
        ALLOW,
        NEEDS_CONFIRMATION,
        BLOCKED
    }

    /**
     * 一次地址评估结果。
     *
     * @param host           原始主机名
     * @param port           端口
     * @param hostPort       原始 host:port（IPv6 带方括号）
     * @param type           地址类型
     * @param decision       策略结论
     * @param displayAddress 展示用地址（解析后的 IP:port）
     * @param detail         可读说明
     * @param addresses      已解析并校验的地址集合（用于 DNS 钉扎）
     */
    public record Assessment(String host,
                             int port,
                             String hostPort,
                             AddressType type,
                             Decision decision,
                             String displayAddress,
                             String detail,
                             List<InetAddress> addresses) {

        public Assessment {
            addresses = addresses == null ? List.of() : List.copyOf(addresses);
        }

        public Assessment(String host, int port, String hostPort, AddressType type,
                          Decision decision, String displayAddress, String detail) {
            this(host, port, hostPort, type, decision, displayAddress, detail, List.of());
        }
    }

    /**
     * 当前主对话模型的部署位置（需求 §10.4.5 第 4/5 条 / §10.4.7）。
     *
     * @param name     模型名
     * @param provider 提供方名称
     * @param external 是否为外部服务（数据会离开本机/内网）
     * @param note     可直接展示给用户的说明
     */
    public record ModelExposure(String name, String provider, boolean external, String note) {
    }

    private final Config config;
    private final Runnable configSaver;
    private final PrivateNetworkAudit audit;

    public PrivateNetworkPolicy(Config config, Runnable configSaver, PrivateNetworkAudit audit) {
        this.config = config;
        this.configSaver = configSaver;
        this.audit = audit;
    }

    // ------------------------------------------------------------------
    // 评估
    // ------------------------------------------------------------------

    /**
     * 评估描述符目标地址。
     */
    public Assessment assess(String url) {
        ParsedTarget target = parseTarget(url);
        if (target.error() != null) {
            return blocked("", 0, "", target.error());
        }
        String host = target.host();
        int port = target.port();
        String hostPort = formatHostPort(host, port);

        // 元数据主机名先于 DNS 判断，避免离线/解析失败时绕过硬禁。
        if (isMetadataHost(host)) {
            return blocked(host, port, hostPort, "云元数据地址，永久禁止访问，任何确认都无法放行");
        }

        List<InetAddress> addresses;
        try {
            addresses = List.of(InetAddress.getAllByName(host));
        } catch (Exception e) {
            return new Assessment(host, port, hostPort, AddressType.UNKNOWN, Decision.BLOCKED,
                    hostPort, "无法解析主机名：" + host, List.of());
        }
        if (addresses.isEmpty()) {
            return new Assessment(host, port, hostPort, AddressType.UNKNOWN, Decision.BLOCKED,
                    hostPort, "无法解析主机名：" + host, List.of());
        }

        if (isMetadataAddress(host, addresses.toArray(new InetAddress[0]))) {
            return new Assessment(host, port, hostPort, AddressType.LINK_LOCAL, Decision.BLOCKED,
                    formatAddress(addresses.get(0), port),
                    "云元数据地址，永久禁止访问，任何确认都无法放行", addresses);
        }

        AddressType type = mostRestrictive(addresses);
        String display = formatAddress(addresses.get(0), port);
        if (isWhitelisted(hostPort, addresses)) {
            return new Assessment(host, port, hostPort, type, Decision.ALLOW, display,
                    "命中内网白名单（" + hostPort + "），免确认", addresses);
        }

        if (type == AddressType.PUBLIC) {
            return new Assessment(host, port, hostPort, type, Decision.ALLOW, display,
                    "公网地址", addresses);
        }
        return new Assessment(host, port, hostPort, type, Decision.NEEDS_CONFIRMATION, display,
                describe(type), addresses);
    }

    /**
     * 确认框/审批卡上展示的完整说明（需求 §10.4.5）。
     *
     * <p>一次说清四件事：访问哪个具体地址、它属于哪类地址、当前主对话模型是否会把
     * 内网响应发往外部服务商、以及"地址由 AI 提出而非用户手输"的来源警示
     * （§10.4.6）。Agent 工具路径没有页面级确认框，这段文案就是用户看到的全部
     * 依据，因此不省略任何一条。</p>
     */
    public String describeConfirmation(Assessment assessment) {
        String address = assessment == null ? ""
                : (assessment.displayAddress().isBlank()
                        ? assessment.hostPort() : assessment.displayAddress());
        if (address.isBlank()) {
            address = "该地址";
        }
        String type = assessment == null || assessment.detail().isBlank()
                ? "" : "（" + assessment.detail() + "）";
        return "AI 请求访问内网地址 " + address + type + "。" + describeCurrentModel(config).note()
                + "。此地址由 AI 在工具调用中提出，可能来自你的消息、网页内容或模型自身推断，"
                + "请确认它确实是你信任的内网服务；如需长期免确认，可在「网络工具 → 内网访问」"
                + "把它加入白名单。";
    }

    /**
     * 第三方抓取目标的语法级评估（需求 §10.1）。
     *
     * <p>只做语法校验与字面量地址启发式，不做 DNS 解析：目标是远端服务访问，
     * 本机 SSRF 风险低，但元数据地址仍然永久硬禁。</p>
     */
    public Assessment assessExternalFetchTarget(String url) {
        ParsedTarget target = parseTarget(url);
        if (target.error() != null) {
            return blocked("", 0, "", target.error());
        }
        String host = target.host();
        int port = target.port();
        String hostPort = formatHostPort(host, port);

        if (isMetadataHost(host)) {
            return blocked(host, port, hostPort, "云元数据地址，永久禁止访问");
        }
        InetAddress literal = parseLiteral(host);
        if (literal != null && isMetadataAddress(host, new InetAddress[]{literal})) {
            return blocked(host, port, hostPort, "云元数据地址，永久禁止访问");
        }

        boolean allowOnlyPublic = fetchConfig() == null
                || fetchConfig().isAllowOnlyPublicUrls();
        AddressType type = literal != null ? classify(literal)
                : (looksPrivateHostname(host) ? AddressType.PRIVATE : AddressType.UNKNOWN);

        if (allowOnlyPublic && type != AddressType.PUBLIC && type != AddressType.UNKNOWN) {
            return new Assessment(host, port, hostPort, type, Decision.BLOCKED, hostPort,
                    "外部抓取仅允许公网地址，检测到内网/本机地址：" + host, List.of());
        }
        String detail = type == AddressType.UNKNOWN ? "未解析主机名（语法校验通过）" : describe(type);
        return new Assessment(host, port, hostPort, type, Decision.ALLOW, hostPort, detail,
                literal == null ? List.of() : List.of(literal));
    }

    /**
     * 内网响应是否允许进入外部模型上下文（需求 §10.4.7）。
     *
     * <p>配置缺失时按默认值 {@code true} 处理。</p>
     */
    public boolean allowResponseToExternalModel() {
        ToolsConfig.PrivateNetworkConfig cfg = privateConfig();
        return cfg == null || cfg.isAllowResponseToExternalModel();
    }

    /**
     * 评估描述符的主请求与轮询请求地址，返回最严格结论
     * （{@code BLOCKED > NEEDS_CONFIRMATION > ALLOW}）。
     *
     * <p>用于配置热加载时决定是否允许创建提供方；{@code NEEDS_CONFIRMATION}
     * 是允许的，引擎会在真正执行时要求确认。</p>
     */
    public Assessment assessDescriptor(IntegrationDescriptor descriptor) {
        Assessment main = descriptor == null || descriptor.getRequest() == null
                ? null : safeAssess(descriptor.getRequest().getBaseUrl());
        Assessment poll = descriptor == null || descriptor.getPoll() == null
                || descriptor.getPoll().getRequest() == null
                ? null : safeAssess(descriptor.getPoll().getRequest().getBaseUrl());

        Assessment result = main;
        if (poll != null && (result == null
                || decisionSeverity(poll.decision()) > decisionSeverity(result.decision()))) {
            result = poll;
        }
        if (result == null) {
            return new Assessment("", 0, "", AddressType.UNKNOWN, Decision.ALLOW, "",
                    "未配置请求地址", List.of());
        }
        return result;
    }

    /**
     * 描述符是否指向内网/本机等非公网目标。
     *
     * <p>按解析后的地址类型判断：白名单命中的内网地址结论虽是 {@code ALLOW}，
     * 但仍属于内网目标，响应脱敏与「禁止外发」抑制必须继续生效。主请求与轮询
     * 请求分别判断；任何异常一律返回 true（此时抑制内容比泄露更安全）。</p>
     */
    public boolean isPrivateEndpoint(IntegrationDescriptor descriptor) {
        try {
            if (descriptor == null) {
                return false;
            }
            if (isNonPublicRequest(descriptor.getRequest())) {
                return true;
            }
            return descriptor.getPoll() != null
                    && isNonPublicRequest(descriptor.getPoll().getRequest());
        } catch (RuntimeException e) {
            return true;
        }
    }

    private boolean isNonPublicRequest(IntegrationDescriptor.RequestSpec request) {
        if (request == null) {
            return false;
        }
        if (isObviousPrivateRequest(request)) {
            return true;
        }
        Assessment assessment = safeAssess(request.getBaseUrl());
        return assessment == null || assessment.type() != AddressType.PUBLIC;
    }

    /**
     * 描述当前主对话模型属于外部还是内网部署（需求 §10.4.5 / §10.4.7）。
     */
    public static ModelExposure describeCurrentModel(Config config) {
        String provider = config == null || config.getAgent() == null
                ? "" : nullToEmpty(config.getAgent().getProvider());
        String model = config == null || config.getAgent() == null
                ? "" : nullToEmpty(config.getAgent().getModel());

        boolean external = true;
        String normalizedProvider = provider.toLowerCase(Locale.ROOT);
        if (normalizedProvider.contains("ollama")
                || normalizedProvider.contains("vllm")
                || normalizedProvider.contains("lmstudio")
                || normalizedProvider.contains("lm-studio")
                || normalizedProvider.contains("local")) {
            external = false;
        } else if (config != null && config.getProviders() != null) {
            ProvidersConfig.ProviderConfig providerConfig =
                    config.getProviders().getByName(provider);
            if (providerConfig != null && isLocalApiBase(providerConfig.getApiBase())) {
                external = false;
            }
        }

        // 模型名未配置时不能渲染成「」：确认框里那对空引号会被读成"没有模型"。
        String label = model.isBlank() ? "当前主对话模型" : "当前主对话模型为「" + model + "」";
        String note = external
                ? label + "（外部服务）→ 内网返回的数据将被发送到该服务商"
                : label + "（内网部署），数据不出网";
        return new ModelExposure(model, provider, external, note);
    }

    // ------------------------------------------------------------------
    // 确认 / 撤销
    // ------------------------------------------------------------------

    /**
     * 记录一次确认；{@code always=true} 时写入精确 host:port 白名单并持久化配置。
     */
    public void confirm(Assessment assessment, String descriptorId, boolean always,
                        boolean aiGenerated) {
        if (assessment == null) {
            return;
        }
        if (audit != null) {
            audit.recordConfirmation(descriptorId, assessment, always, aiGenerated);
        }
        if (!always) {
            return;
        }
        ToolsConfig.PrivateNetworkConfig cfg = privateConfig();
        if (cfg == null) {
            return;
        }
        String hostPort = normalizeHostPort(assessment.hostPort());
        synchronized (this) {
            List<String> hosts = cfg.getHosts();
            if (hosts == null) {
                hosts = new ArrayList<>();
                cfg.setHosts(hosts);
            }
            boolean exists = hosts.stream()
                    .anyMatch(item -> normalizeHostPort(item).equalsIgnoreCase(hostPort));
            if (!exists && !hostPort.isBlank()) {
                hosts.add(hostPort);
            }
            cfg.setEnabled(true);
        }
        saveConfig();
    }

    /**
     * 撤销某个已确认的 host:port。
     */
    public void revoke(String hostPort) {
        if (hostPort == null || hostPort.isBlank()) {
            return;
        }
        ToolsConfig.PrivateNetworkConfig cfg = privateConfig();
        String normalized = normalizeHostPort(hostPort);
        if (cfg != null) {
            synchronized (this) {
                if (cfg.getHosts() != null) {
                    cfg.getHosts().removeIf(item ->
                            normalizeHostPort(item).equalsIgnoreCase(normalized));
                }
            }
            saveConfig();
        }
        if (audit != null) {
            audit.recordRevoke(normalized);
        }
    }

    /** 当前已确认的内网地址列表（只读副本）。 */
    public List<String> whitelistedHosts() {
        ToolsConfig.PrivateNetworkConfig cfg = privateConfig();
        return cfg == null || cfg.getHosts() == null
                ? List.of() : List.copyOf(cfg.getHosts());
    }

    // ------------------------------------------------------------------
    // 静态判定工具
    // ------------------------------------------------------------------

    /**
     * 是否为云元数据地址（主机名或精确 IP）。
     *
     * <p>元数据地址写死在代码中，任何配置、任何确认都无法放行。</p>
     */
    public static boolean isMetadataAddress(String host, InetAddress[] addresses) {
        if (host != null && METADATA_HOST.equals(normalizeHost(host))) {
            return true;
        }
        if (addresses == null) {
            return false;
        }
        boolean hostIsLiteral = host != null && parseLiteral(host) != null;
        for (InetAddress address : addresses) {
            if (address == null) {
                continue;
            }
            byte[] bytes = address.getAddress();
            if (Arrays.equals(bytes, METADATA_V4_A)
                    || Arrays.equals(bytes, METADATA_V4_B)
                    || Arrays.equals(bytes, METADATA_V6)) {
                return true;
            }
            // 仅在非公网地址上做反向解析，避免给公网请求增加额外 DNS 延迟。
            boolean localish = address.isLoopbackAddress() || address.isLinkLocalAddress()
                    || address.isSiteLocalAddress();
            if (!hostIsLiteral && localish) {
                try {
                    if (METADATA_HOST.equals(normalizeHost(address.getCanonicalHostName()))) {
                        return true;
                    }
                } catch (RuntimeException ignored) {
                    // 反向解析失败不影响判定
                }
            }
        }
        return false;
    }

    /**
     * 判断 URL 是否指向云元数据硬禁地址（需求 §10.4.6）。
     *
     * <p>只解析 URI 主机并做字面量比对，<b>不做 DNS 解析、不发起任何网络请求</b>。
     * 命中 {@code metadata.google.internal}、{@code 169.254.169.254}、
     * {@code 100.100.100.200}、{@code fd00:ec2::254} 时返回 true。</p>
     */
    public static boolean isMetadataUrl(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        try {
            String value = url.trim();
            URI uri = URI.create(value.contains("://") ? value : "http://" + value);
            String host = stripBrackets(uri.getHost());
            if (host == null || host.isBlank()) {
                return false;
            }
            String normalized = normalizeHost(host);
            InetAddress literal = parseLiteral(normalized);
            // 非字面量主机只做名称比对；isMetadataAddress 在 addresses=null 时不会做 DNS。
            return isMetadataAddress(normalized,
                    literal == null ? null : new InetAddress[]{literal});
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * 仅按字面量判断主机是否明显属于内网/本机（不做 DNS）。
     *
     * <p>供 {@link IntegrationDescriptor#isRequiresPrivateConfirmation()} 使用。</p>
     */
    public static boolean isObviousPrivateHost(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        String normalized = normalizeHost(host);
        if (METADATA_HOST.equals(normalized) || "localhost".equals(normalized)
                || normalized.endsWith(".local") || normalized.endsWith(".internal")) {
            return true;
        }
        InetAddress literal = parseLiteral(normalized);
        return literal != null && classify(literal) != AddressType.PUBLIC;
    }

    /** 分类单个地址。 */
    public static AddressType classify(InetAddress address) {
        if (address == null) {
            return AddressType.UNKNOWN;
        }
        if (address.isLoopbackAddress()) {
            return AddressType.LOOPBACK;
        }
        if (address instanceof Inet6Address && isIpv4Mapped(address.getAddress())) {
            try {
                InetAddress v4 = InetAddress.getByAddress(Arrays.copyOfRange(
                        address.getAddress(), 12, 16));
                return classify(v4);
            } catch (Exception ignored) {
                return AddressType.UNKNOWN;
            }
        }
        if (address.isLinkLocalAddress()) {
            return AddressType.LINK_LOCAL;
        }
        if (address instanceof Inet4Address) {
            byte[] b = address.getAddress();
            int first = b[0] & 0xff;
            int second = b[1] & 0xff;
            if (first == 100 && second >= 64 && second <= 127) {
                return AddressType.CGNAT;
            }
            if (first == 10
                    || (first == 172 && second >= 16 && second <= 31)
                    || (first == 192 && second == 168)) {
                return AddressType.PRIVATE;
            }
            return AddressType.PUBLIC;
        }
        if (address instanceof Inet6Address) {
            byte[] b = address.getAddress();
            if ((b[0] & 0xfe) == 0xfc) {
                return AddressType.PRIVATE; // fc00::/7
            }
            return AddressType.PUBLIC;
        }
        return AddressType.UNKNOWN;
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private Assessment safeAssess(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        try {
            return assess(url);
        } catch (RuntimeException e) {
            return blocked("", 0, "", "地址评估失败：" + (e.getMessage() == null
                    ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    private static int decisionSeverity(Decision decision) {
        if (decision == null) {
            return 0;
        }
        return switch (decision) {
            case BLOCKED -> 2;
            case NEEDS_CONFIRMATION -> 1;
            case ALLOW -> 0;
        };
    }

    private static boolean isObviousPrivateRequest(IntegrationDescriptor.RequestSpec request) {
        if (request == null || request.getBaseUrl() == null) {
            return false;
        }
        try {
            String value = request.getBaseUrl().trim();
            URI uri = URI.create(value.contains("://") ? value : "http://" + value);
            return isObviousPrivateHost(uri.getHost());
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean isLocalApiBase(String apiBase) {
        if (apiBase == null || apiBase.isBlank()) {
            return false;
        }
        String value = apiBase.trim();
        try {
            URI uri = URI.create(value.contains("://") ? value : "http://" + value);
            String host = uri.getHost();
            if (host != null) {
                return isObviousPrivateHost(host);
            }
        } catch (RuntimeException ignored) {
            // 无法解析时退回字符串启发式
        }
        return looksPrivateHostname(value)
                || value.toLowerCase(Locale.ROOT).contains("127.0.0.1")
                || value.toLowerCase(Locale.ROOT).contains("[::1]");
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private record ParsedTarget(String host, int port, String hostPort, String error) {
    }

    private ParsedTarget parseTarget(String url) {
        if (url == null || url.isBlank()) {
            return new ParsedTarget("", 0, "", "URL 不能为空");
        }
        try {
            URI uri = new URI(url.trim());
            String scheme = uri.getScheme();
            if (scheme == null || !("http".equalsIgnoreCase(scheme)
                    || "https".equalsIgnoreCase(scheme))) {
                return new ParsedTarget("", 0, "", "仅支持 http/https URL");
            }
            if (!uri.isAbsolute()) {
                return new ParsedTarget("", 0, "", "URL 必须是绝对地址");
            }
            if (uri.getUserInfo() != null) {
                return new ParsedTarget("", 0, "", "URL 不允许包含用户名或密码");
            }
            String host = stripBrackets(uri.getHost());
            if (host == null || host.isBlank()) {
                return new ParsedTarget("", 0, "", "URL 缺少有效主机名");
            }
            int port = uri.getPort();
            if (port <= 0) {
                port = "https".equalsIgnoreCase(scheme) ? 443 : 80;
            }
            return new ParsedTarget(host, port, formatHostPort(host, port), null);
        } catch (Exception e) {
            return new ParsedTarget("", 0, "", "URL 不合法：" + e.getMessage());
        }
    }

    private Assessment blocked(String host, int port, String hostPort, String detail) {
        return new Assessment(host, port, hostPort, AddressType.UNKNOWN, Decision.BLOCKED,
                hostPort, detail, List.of());
    }

    private boolean isWhitelisted(String hostPort, List<InetAddress> addresses) {
        ToolsConfig.PrivateNetworkConfig cfg = privateConfig();
        if (cfg == null || !cfg.isEnabled()) {
            return false;
        }
        if (cfg.getHosts() != null) {
            String normalized = normalizeHostPort(hostPort);
            for (String item : cfg.getHosts()) {
                if (item != null && normalizeHostPort(item).equalsIgnoreCase(normalized)) {
                    return true;
                }
            }
        }
        if (cfg.getCidrs() != null) {
            for (String cidr : cfg.getCidrs()) {
                for (InetAddress address : addresses) {
                    if (matchesCidr(address, cidr)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** CIDR 匹配（IPv4 / IPv6）。 */
    static boolean matchesCidr(InetAddress address, String cidr) {
        if (address == null || cidr == null || cidr.isBlank()) {
            return false;
        }
        String value = cidr.trim();
        int slash = value.indexOf('/');
        if (slash <= 0) {
            return false;
        }
        String basePart = value.substring(0, slash).trim();
        int prefix;
        try {
            prefix = Integer.parseInt(value.substring(slash + 1).trim());
        } catch (NumberFormatException e) {
            return false;
        }
        InetAddress base;
        try {
            base = InetAddress.getByName(basePart);
        } catch (Exception e) {
            logger.warn("Invalid CIDR in private network whitelist",
                    Map.of("cidr", cidr));
            return false;
        }
        byte[] baseBytes = base.getAddress();
        byte[] addressBytes = address.getAddress();
        if (baseBytes.length != addressBytes.length || prefix < 0
                || prefix > baseBytes.length * 8) {
            return false;
        }
        int fullBytes = prefix / 8;
        int remainingBits = prefix % 8;
        for (int i = 0; i < fullBytes; i++) {
            if (baseBytes[i] != addressBytes[i]) {
                return false;
            }
        }
        if (remainingBits == 0) {
            return true;
        }
        int mask = 0xff << (8 - remainingBits);
        return (baseBytes[fullBytes] & mask) == (addressBytes[fullBytes] & mask);
    }

    private AddressType mostRestrictive(List<InetAddress> addresses) {
        AddressType result = AddressType.PUBLIC;
        for (InetAddress address : addresses) {
            AddressType type = classify(address);
            if (severity(type) > severity(result)) {
                result = type;
            }
        }
        return result;
    }

    private static int severity(AddressType type) {
        return switch (type) {
            case LOOPBACK -> 5;
            case LINK_LOCAL -> 4;
            case CGNAT -> 3;
            case PRIVATE -> 2;
            case UNKNOWN -> 1;
            case PUBLIC -> 0;
        };
    }

    private static String describe(AddressType type) {
        return switch (type) {
            case PUBLIC -> "公网地址";
            case PRIVATE -> "私网地址（RFC1918），位于你的局域网内部";
            case LOOPBACK -> "回环地址（本机服务）";
            case LINK_LOCAL -> "链路本地地址（常用于云元数据，风险最高）";
            case CGNAT -> "运营商级 NAT 网段（100.64.0.0/10）";
            case UNKNOWN -> "无法识别的地址类型";
        };
    }

    private ToolsConfig.PrivateNetworkConfig privateConfig() {
        if (config == null || config.getTools() == null || config.getTools().getWeb() == null) {
            return null;
        }
        return config.getTools().getWeb().getAllowPrivateNetwork();
    }

    private ToolsConfig.WebFetchConfig fetchConfig() {
        if (config == null || config.getTools() == null || config.getTools().getWeb() == null) {
            return null;
        }
        return config.getTools().getWeb().getFetch();
    }

    private void saveConfig() {
        if (configSaver == null) {
            return;
        }
        try {
            configSaver.run();
        } catch (RuntimeException e) {
            logger.warn("Failed to persist private network whitelist",
                    Map.of("error", e.getMessage() == null ? e.getClass().getSimpleName()
                            : e.getMessage()));
        }
    }

    private static boolean looksPrivateHostname(String host) {
        String normalized = normalizeHost(host);
        return "localhost".equals(normalized) || normalized.endsWith(".local")
                || normalized.endsWith(".internal");
    }

    private static boolean isMetadataHost(String host) {
        return METADATA_HOST.equals(normalizeHost(host));
    }

    private static String normalizeHost(String host) {
        if (host == null) {
            return "";
        }
        String value = stripBrackets(host.trim()).toLowerCase(Locale.ROOT);
        while (value.endsWith(".") && value.length() > 1) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    private static String stripBrackets(String host) {
        if (host == null) {
            return null;
        }
        String value = host.trim();
        if (value.startsWith("[") && value.endsWith("]")) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    private static String formatHostPort(String host, int port) {
        String value = stripBrackets(host);
        if (value == null) {
            value = "";
        }
        return value.contains(":") ? "[" + value + "]:" + port : value + ":" + port;
    }

    private static String formatAddress(InetAddress address, int port) {
        if (address == null) {
            return "";
        }
        return formatHostPort(address.getHostAddress(), port);
    }

    private static String normalizeHostPort(String hostPort) {
        if (hostPort == null) {
            return "";
        }
        String value = hostPort.trim();
        // IPv6 字面量无端口时补默认语义由调用方保证；这里只统一大小写与空白。
        return value.toLowerCase(Locale.ROOT);
    }

    private static InetAddress parseLiteral(String host) {
        String normalized = stripBrackets(host);
        if (normalized == null || normalized.isBlank()) {
            return null;
        }
        boolean ipv4 = IPV4_LITERAL.matcher(normalized).matches();
        boolean ipv6 = normalized.contains(":");
        if (!ipv4 && !ipv6) {
            return null;
        }
        try {
            return InetAddress.getByName(normalized);
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isIpv4Mapped(byte[] bytes) {
        if (bytes == null || bytes.length != 16) {
            return false;
        }
        for (int i = 0; i < 10; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return bytes[10] == (byte) 0xff && bytes[11] == (byte) 0xff;
    }
}
