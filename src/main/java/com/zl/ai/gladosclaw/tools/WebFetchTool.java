package com.zl.ai.gladosclaw.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.security.SsrfGuard;
import okhttp3.OkHttpClient;
import okhttp3.Dns;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.BufferedSource;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.InetAddress;
import java.util.Arrays;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 网页内容获取工具
 * 用于获取网页内容并提取可读文本
 *
 * <p>安全设计（P0-SEC-03 整改）：</p>
 * <ul>
 *   <li>发起连接前通过 {@link SsrfGuard} 解析并校验全部 DNS 记录，拒绝内网/回环/元数据地址；</li>
 *   <li>关闭自动重定向，改为逐跳重新解析、逐跳校验（最多 {@link SsrfGuard#MAX_REDIRECTS} 跳）；</li>
 *   <li>响应体流式读取并设硬上限 {@link #MAX_RESPONSE_BYTES}，防止内存耗尽。</li>
 * </ul>
 */
public class WebFetchTool implements Tool {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");
    private static final ObjectMapper objectMapper = new ObjectMapper();
    private static final String USER_AGENT = "Mozilla/5.0 (compatible; gladosclaw/1.0)";

    /** 响应体最大字节数（2MB），超限即中止 */
    private static final long MAX_RESPONSE_BYTES = 2L * 1024 * 1024;

    private final int maxChars;
    private final OkHttpClient httpClient;

    // 从 HTML 中移除的模式
    private static final Pattern SCRIPT_PATTERN = Pattern.compile("<script[\\s\\S]*?</script>", Pattern.CASE_INSENSITIVE);
    private static final Pattern STYLE_PATTERN = Pattern.compile("<style[\\s\\S]*?</style>", Pattern.CASE_INSENSITIVE);
    private static final Pattern TAG_PATTERN = Pattern.compile("<[^>]+>");
    private static final Pattern WHITESPACE_PATTERN = Pattern.compile("\\s+");

    public WebFetchTool(int maxChars) {
        this.maxChars = maxChars > 0 ? maxChars : 50000;
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                // 关闭自动重定向：重定向跳数由本工具手动控制并逐跳重新做 SSRF 校验
                .followRedirects(false)
                .followSslRedirects(false)
                .build();
    }

    @Override
    public String name() {
        return "web_fetch";
    }

    @Override
    public String description() {
        return "获取 URL 并提取可读内容（HTML 转文本）。用于获取天气信息、新闻、文章或任何网页内容。";
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> params = new HashMap<>();
        params.put("type", "object");

        Map<String, Object> properties = new HashMap<>();

        Map<String, Object> urlParam = new HashMap<>();
        urlParam.put("type", "string");
        urlParam.put("description", "要获取的 URL");
        properties.put("url", urlParam);

        Map<String, Object> maxCharsParam = new HashMap<>();
        maxCharsParam.put("type", "integer");
        maxCharsParam.put("description", "最大提取字符数");
        maxCharsParam.put("minimum", 100);
        properties.put("maxChars", maxCharsParam);

        params.put("properties", properties);
        params.put("required", new String[]{"url"});

        return params;
    }

    @Override
    public String execute(Map<String, Object> args) throws ToolException {
        String urlStr = (String) args.get("url");
        if (urlStr == null || urlStr.isEmpty()) {
            throw new IllegalArgumentException("url 参数是必需的");
        }

        int max = maxChars;
        Object maxObj = args.get("maxChars");
        if (maxObj instanceof Number) {
            int m = ((Number) maxObj).intValue();
            if (m > 100) {
                max = m;
            }
        }

        try {
            return fetchWithRedirects(urlStr, max);
        } catch (ToolException e) {
            throw e;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new ToolException("获取网页内容失败: " + e.getMessage(), e);
        }
    }

    /**
     * 手动跟随重定向逐跳获取内容，每一跳都重新做 scheme / host / SSRF 校验。
     */
    private String fetchWithRedirects(String startUrl, int max) throws ToolException, java.io.IOException {
        String current = startUrl;
        for (int hop = 0; hop <= SsrfGuard.MAX_REDIRECTS; hop++) {
            URI uri = validateUrl(current);

            Request request = new Request.Builder()
                    .url(current)
                    .header("User-Agent", USER_AGENT)
                    .build();

            InetAddress[] pinned = SsrfGuard.resolveAndValidate(uri.getHost());
            OkHttpClient pinnedClient = httpClient.newBuilder()
                    .dns(host -> host.equalsIgnoreCase(uri.getHost())
                            ? Arrays.asList(pinned) : Dns.SYSTEM.lookup(host))
                    .build();
            try (Response response = pinnedClient.newCall(request).execute()) {
                int code = response.code();

                // 处理重定向：逐跳重新校验
                if (code >= 300 && code < 400) {
                    String location = response.header("Location");
                    if (location == null || location.isEmpty()) {
                        return "错误: HTTP " + code + " (重定向缺少 Location 头)";
                    }
                    URI next;
                    try {
                        next = uri.resolve(location);
                    } catch (IllegalArgumentException e) {
                        return "错误: 无效的重定向地址 " + location;
                    }
                    // 校验重定向目标（scheme + host）
                    validateRedirectTarget(next);
                    current = next.toString();
                    continue;
                }

                if (!response.isSuccessful()) {
                    return "错误: HTTP " + code;
                }

                return processBody(response, current, code, max);
            }
        }
        throw new ToolException("重定向次数超过 " + SsrfGuard.MAX_REDIRECTS + " 次");
    }

    /**
     * 校验起始 URL：scheme 必须为 http/https，host 必须存在，且通过 SSRF 守卫。
     */
    private URI validateUrl(String urlStr) throws ToolException {
        URI uri;
        try {
            uri = new URI(urlStr);
        } catch (Exception e) {
            throw new IllegalArgumentException("无效的 URL: " + e.getMessage());
        }

        String scheme = uri.getScheme();
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("只允许 http/https URL");
        }

        if (uri.getHost() == null || uri.getHost().isEmpty()) {
            throw new IllegalArgumentException("URL 中缺少域名");
        }

        try {
            SsrfGuard.validate(uri);
        } catch (SecurityException e) {
            throw new IllegalArgumentException(e.getMessage());
        }
        return uri;
    }

    /**
     * 校验重定向目标：同样要求 http/https scheme 且通过 SSRF 校验。
     */
    private void validateRedirectTarget(URI next) throws ToolException {
        String scheme = next.getScheme();
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new ToolException("重定向目标只允许 http/https: " + next);
        }
        if (next.getHost() == null || next.getHost().isEmpty()) {
            throw new ToolException("重定向目标缺少域名: " + next);
        }
        try {
            SsrfGuard.validate(next);
        } catch (SecurityException e) {
            throw new ToolException("重定向目标被拒绝: " + e.getMessage());
        }
    }

    /**
     * 流式读取响应体（硬上限 {@link #MAX_RESPONSE_BYTES}），并提取可读文本。
     */
    private String processBody(Response response, String url, int httpCode, int max) throws ToolException {
        ResponseBody body = response.body();
        if (body == null) {
            return "错误: 响应无内容";
        }

        String rawBody = readBodyWithLimit(body);
        String contentType = response.header("Content-Type", "");

        String text;
        String extractor;

        if (contentType.contains("application/json")) {
            try {
                JsonNode json = objectMapper.readTree(rawBody);
                text = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(json);
                extractor = "json";
            } catch (Exception e) {
                text = rawBody;
                extractor = "raw";
            }
        } else if (contentType.contains("text/html")
                || rawBody.trim().startsWith("<!DOCTYPE")
                || rawBody.trim().toLowerCase().startsWith("<html")) {
            text = extractText(rawBody);
            extractor = "text";
        } else {
            text = rawBody;
            extractor = "raw";
        }

        boolean truncated = text.length() > max;
        if (truncated) {
            text = text.substring(0, max);
        }

        Map<String, Object> result = new HashMap<>();
        result.put("url", url);
        result.put("status", httpCode);
        result.put("extractor", extractor);
        result.put("truncated", truncated);
        result.put("length", text.length());
        result.put("text", text);

        try {
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new ToolException("序列化结果失败", e);
        }
    }

    /**
     * 流式读取响应体，累计字节数超过 {@link #MAX_RESPONSE_BYTES} 立即中止并报错。
     */
    private String readBodyWithLimit(ResponseBody body) throws ToolException {
        long declared = body.contentLength();
        if (declared > MAX_RESPONSE_BYTES) {
            throw new ToolException("响应体超过大小限制 (" + MAX_RESPONSE_BYTES / 1024 + "KB)");
        }
        try (BufferedSource source = body.source()) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            long total = 0;
            int n;
            while ((n = source.read(buf)) != -1) {
                total += n;
                if (total > MAX_RESPONSE_BYTES) {
                    throw new ToolException("响应体超过大小限制 (" + MAX_RESPONSE_BYTES / 1024 + "KB)");
                }
                baos.write(buf, 0, n);
            }
            return baos.toString(StandardCharsets.UTF_8);
        } catch (ToolException e) {
            throw e;
        } catch (Exception e) {
            throw new ToolException("读取响应体失败", e);
        }
    }

    private String extractText(String html) {
        // 移除 script 和 style 标签
        String result = SCRIPT_PATTERN.matcher(html).replaceAll("");
        result = STYLE_PATTERN.matcher(result).replaceAll("");

        // 移除所有 HTML 标签
        result = TAG_PATTERN.matcher(result).replaceAll(" ");

        // 规范化空白字符
        result = WHITESPACE_PATTERN.matcher(result.trim()).replaceAll(" ");

        return result;
    }
}
