package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.imagetask.TaskHttpClient;
import com.zl.ai.gladosclaw.tools.GeneratedImageStore;

import java.io.IOException;
import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 普通聊天文本中图片 Markdown 的兼容性恢复（需求 FR-08 / §7.1）。
 *
 * <p>背景：某些供应商会在普通聊天回复里直接输出
 * {@code ![image](https://host/result.png)}。这类外链是临时的，直接进会话历史
 * 违反"图片结果必须落盘"的统一资产链路。本类在回复持久化前做一次<b>兜底</b>恢复：
 * 仅当 URL 的主机属于受信范围（已配置 Provider 的 api_base 主机）时，服务端下载、
 * 魔数校验并经 {@link GeneratedImageStore} 落盘登记归属，然后把 Markdown 里的外链
 * 替换为工作空间相对引用。</p>
 *
 * <p>边界（需求 §1.3/FR-08）：</p>
 * <ul>
 *   <li>这只是兼容性兜底，<b>不是</b>主生图实现，不得据此认定生图任务成功；</li>
 *   <li>主机不在受信范围、下载失败或内容不是图片时，保持原文不动并计数跳过；</li>
 *   <li>恢复动作记日志（不含 URL 原文与正文），流式结束不完整的状态由上层如实标注。</li>
 * </ul>
 */
public final class ChatImageMarkdownRecovery {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.image.recovery");

    /** Markdown 图片语法（含带空格的常见变体）。 */
    private static final Pattern IMAGE_MARKDOWN =
            Pattern.compile("!\\[([^\\]]*)]\\((https?://[^)\\s]+)\\)");

    /** 单张恢复图片的大小上限：与生图链路一致。 */
    private static final long MAX_IMAGE_BYTES = 8 * 1024 * 1024;

    private final GeneratedImageStore store;
    private final TaskHttpClient http;
    private final Set<String> allowedHosts;
    /** 允许使用 HTTP（非 TLS）的主机：只包含管理员显式配置为 http:// 的 Provider。 */
    private final Set<String> insecureHosts;
    /** 解析结果为回环/私网的受信主机：只做解析与钉扎，不套用公网 SSRF 黑名单。 */
    private final Set<String> privateTrustedHosts;

    /** 仅 HTTPS（默认）：任何 http:// 外链都不下载。 */
    ChatImageMarkdownRecovery(GeneratedImageStore store, TaskHttpClient http, Set<String> allowedHosts) {
        this(store, http, allowedHosts, Set.of());
    }

    ChatImageMarkdownRecovery(GeneratedImageStore store, TaskHttpClient http, Set<String> allowedHosts,
                              Set<String> insecureHosts) {
        this.store = store;
        this.http = http;
        this.allowedHosts = allowedHosts;
        this.insecureHosts = insecureHosts == null ? Set.of() : insecureHosts;
        // 与生图任务引擎同一套判定：管理员显式配置的本地/内网 Provider 主机
        // （解析结果本身受限）只做解析与钉扎，不套用公网 SSRF 黑名单。
        Set<String> trusted = new HashSet<>();
        for (String host : allowedHosts) {
            try {
                com.zl.ai.gladosclaw.security.SsrfGuard.resolveAndValidate(host);
            } catch (RuntimeException e) {
                trusted.add(host);
            }
        }
        this.privateTrustedHosts = trusted;
    }

    /**
     * 按当前配置构建恢复器：受信主机 = 所有已配置 Provider 的 api_base 主机。
     *
     * <p>这是"严格白名单"的保守取法——普通聊天文本里的外链来源不可信，
     * 只有管理员显式配置过的图片服务主机才允许下载。</p>
     */
    public static ChatImageMarkdownRecovery forConfig(Config config) {
        Set<String> hosts = new HashSet<>();
        Set<String> insecure = new HashSet<>();
        ProvidersConfig providers = config == null ? null : config.getProviders();
        if (providers != null) {
            for (String name : providers.getProviderNames()) {
                ProvidersConfig.ProviderConfig provider = providers.getByName(name);
                if (provider == null || !provider.hasApiBase()) continue;
                try {
                    URI uri = TaskHttpClient.parseUri(provider.getApiBase(), "api_base");
                    if (uri.getHost() != null) {
                        String host = uri.getHost().toLowerCase(Locale.ROOT);
                        hosts.add(host);
                        // 管理员显式把 api_base 配成 http:// 时，该主机允许 HTTP：
                        // 与生图任务的 allow_insecure_http 语义一致（本机/受信内网 Provider）
                        if ("http".equalsIgnoreCase(uri.getScheme())) insecure.add(host);
                    }
                } catch (IOException e) {
                    // 单个 provider 的 apiBase 非法只影响它自己；其余照常收集
                }
            }
        }
        GeneratedImageStore store = new GeneratedImageStore(
                config == null ? null : config.getWorkspacePath(),
                com.zl.ai.gladosclaw.web.session.AttachmentOwnershipStore.shared(
                        config == null ? null : config.getWorkspacePath()));
        return new ChatImageMarkdownRecovery(store, new TaskHttpClient(), hosts, insecure);
    }

    /** 恢复结果。 */
    public record Result(String content, int recovered, int skipped) {}

    /** 受信主机集合（测试用）。 */
    Set<String> allowedHosts() {
        return allowedHosts;
    }

    /**
     * 扫描并恢复内容中的图片 Markdown。
     *
     * @param content 助手回复正文
     * @param owner   可信 actor（归属登记用）
     */
    public Result recover(String content, String owner) {
        if (content == null || content.isEmpty() || !content.contains("![")
                || allowedHosts.isEmpty()) {
            return new Result(content, 0, 0);
        }
        Matcher matcher = IMAGE_MARKDOWN.matcher(content);
        StringBuilder result = new StringBuilder();
        int recovered = 0;
        int skipped = 0;
        int last = 0;
        while (matcher.find()) {
            String alt = matcher.group(1);
            String url = matcher.group(2);
            String replacement = null;
            try {
                replacement = recoverOne(url, alt, owner);
            } catch (Exception e) {
                logger.warn("Chat image markdown recovery failed; keeping original link", Map.of(
                        "host", hostOf(url),
                        "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            }
            result.append(content, last, matcher.start());
            if (replacement != null) {
                result.append(replacement);
                recovered++;
            } else {
                result.append(matcher.group());
                skipped++;
            }
            last = matcher.end();
        }
        result.append(content.substring(last));
        if (recovered > 0) {
            logger.info("Chat image markdown recovered as workspace asset", Map.of(
                    "recovered", recovered, "skipped", skipped));
        }
        return new Result(result.toString(), recovered, skipped);
    }

    /**
     * 恢复单个外链：受信主机 → 服务端下载 → 魔数校验 → 落盘登记 → 相对引用。
     * 任一步失败返回 null（保持原文）。
     */
    private String recoverOne(String url, String alt, String owner) throws IOException {
        URI uri = TaskHttpClient.parseUri(url, "图片链接");
        String host = uri.getHost();
        if (host == null || !allowedHosts.contains(host.toLowerCase(Locale.ROOT))) {
            logger.warn("Chat image link host is not trusted; keeping original link",
                    Map.of("host", String.valueOf(host)));
            return null;
        }
        // 普通聊天里的外链不带凭据：Bearer 只在生图任务自己的下载路径注入（需求 §8.7）
        TaskHttpClient.HttpResult result = http.get(uri, Map.of(),
                new TaskHttpClient.HostPolicy(allowedHosts, privateTrustedHosts,
                        insecureHosts.contains(host.toLowerCase(Locale.ROOT))),
                MAX_IMAGE_BYTES, System.currentTimeMillis() + 30_000L, null);
        if (result.status() < 200 || result.status() >= 300) {
            throw new IOException("HTTP " + result.status());
        }
        String mime = sniffMime(result.body());
        if (mime == null) {
            throw new IOException("内容不是受支持的图片格式");
        }
        var stored = store.store(mime, java.util.Base64.getEncoder().encodeToString(result.body()), owner);
        // 外链替换为工作空间相对引用：历史里不保留第三方临时地址（需求 FR-07/FR-08）
        return "![" + (alt == null ? "" : alt) + "](" + stored.reference() + ")";
    }

    /** 魔数嗅探（与 GeneratedImageStore/下载层同一套格式判定）。 */
    private static String sniffMime(byte[] bytes) {
        for (String mime : List.of("image/png", "image/jpeg", "image/gif", "image/webp")) {
            if (GeneratedImageStore.matchesFormat(bytes, mime)) return mime;
        }
        return null;
    }

    private static String hostOf(String url) {
        try {
            URI uri = TaskHttpClient.parseUri(url, "url");
            return String.valueOf(uri.getHost());
        } catch (IOException e) {
            return "";
        }
    }
}
