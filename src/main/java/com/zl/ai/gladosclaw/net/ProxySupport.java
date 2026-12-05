package com.zl.ai.gladosclaw.net;

import okhttp3.Credentials;
import okhttp3.OkHttpClient;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.net.PasswordAuthentication;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** Desktop sidecar outbound proxy configuration shared by all HTTP stacks. */
public final class ProxySupport {
    private static final String ENABLED = "GLADOS_DESKTOP_PROXY_ENABLED";
    private static final String TYPE = "GLADOS_DESKTOP_PROXY_TYPE";
    private static final String HOST = "GLADOS_DESKTOP_PROXY_HOST";
    private static final String PORT = "GLADOS_DESKTOP_PROXY_PORT";
    private static final String USERNAME = "GLADOS_DESKTOP_PROXY_USERNAME";
    private static final String PASSWORD = "GLADOS_DESKTOP_PROXY_PASSWORD";
    private static final String NO_PROXY = "GLADOS_DESKTOP_PROXY_NO_PROXY";

    private static final Config CONFIG = Config.fromEnvironment();
    private static final ProxySelector SELECTOR = new Selector(CONFIG);

    private ProxySupport() {}

    /** Installs JDK defaults used by HttpURLConnection and the default ProxySelector. */
    public static void initialize() {
        if (!CONFIG.enabled) return;
        if (CONFIG.type == Type.HTTP) {
            System.setProperty("http.proxyHost", CONFIG.host);
            System.setProperty("http.proxyPort", Integer.toString(CONFIG.port));
            System.setProperty("https.proxyHost", CONFIG.host);
            System.setProperty("https.proxyPort", Integer.toString(CONFIG.port));
            System.setProperty("http.nonProxyHosts", CONFIG.jdkNoProxy());
        } else {
            System.setProperty("socksProxyHost", CONFIG.host);
            System.setProperty("socksProxyPort", Integer.toString(CONFIG.port));
            System.setProperty("socksNonProxyHosts", CONFIG.jdkNoProxy());
        }
        if (CONFIG.hasCredentials()) {
            java.net.Authenticator.setDefault(new java.net.Authenticator() {
                @Override protected PasswordAuthentication getPasswordAuthentication() {
                    if (getRequestorType() == RequestorType.PROXY
                            && (getRequestingHost() == null || getRequestingHost().equalsIgnoreCase(CONFIG.host))) {
                        return new PasswordAuthentication(CONFIG.username, CONFIG.password.toCharArray());
                    }
                    return null;
                }
            });
        }
    }

    public static OkHttpClient.Builder apply(OkHttpClient.Builder builder) {
        initialize();
        if (!CONFIG.enabled) return builder;
        builder.proxySelector(SELECTOR);
        if (CONFIG.hasCredentials()) {
            builder.proxyAuthenticator((route, response) -> {
                if (response.request().header("Proxy-Authorization") != null) return null;
                String value = Credentials.basic(CONFIG.username, CONFIG.password);
                return response.request().newBuilder().header("Proxy-Authorization", value).build();
            });
        }
        return builder;
    }

    public static HttpClient.Builder apply(HttpClient.Builder builder) {
        initialize();
        if (CONFIG.enabled) builder.proxy(SELECTOR);
        return builder;
    }

    /** Performs a small outbound request using the active Java proxy configuration. */
    public static TestResult test() {
        if (!CONFIG.enabled) return new TestResult(true, 0, "当前未启用代理，使用直连");
        try {
            HttpClient client = apply(HttpClient.newBuilder())
                    .connectTimeout(Duration.ofSeconds(10)).build();
            var response = client.send(java.net.http.HttpRequest.newBuilder()
                            .uri(URI.create("https://api.github.com/"))
                            .header("User-Agent", "GLaDOS-Desktop-Proxy-Test")
                            .GET().build(), java.net.http.HttpResponse.BodyHandlers.discarding());
            return new TestResult(response.statusCode() >= 200 && response.statusCode() < 500,
                    response.statusCode(), response.statusCode() < 500 ? "代理连接成功" : "代理返回 HTTP " + response.statusCode());
        } catch (Exception e) {
            return new TestResult(false, 0, "代理连接失败：" + safeMessage(e));
        }
    }

    private static String safeMessage(Exception e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) return e.getClass().getSimpleName();
        return message.replaceAll("(?i)(password|passwd|pwd|token|credential)[=:][^\\s,;]+", "$1=***");
    }

    public record TestResult(boolean ok, int status, String message) {}

    private enum Type { HTTP, SOCKS5 }

    private record Config(boolean enabled, Type type, String host, int port, String username,
                          String password, List<String> noProxy) {
        static Config fromEnvironment() {
            boolean enabled = "true".equalsIgnoreCase(System.getenv(ENABLED));
            String host = value(HOST);
            int port;
            try { port = Integer.parseInt(value(PORT)); } catch (NumberFormatException e) { port = 0; }
            if (host.isBlank() || port < 1 || port > 65535) enabled = false;
            Type type = "socks5".equalsIgnoreCase(value(TYPE)) ? Type.SOCKS5 : Type.HTTP;
            return new Config(enabled, type, host, port, value(USERNAME), System.getenv().getOrDefault(PASSWORD, ""),
                    parseNoProxy(value(NO_PROXY)));
        }

        boolean hasCredentials() { return !username.isBlank() && !password.isEmpty(); }

        String jdkNoProxy() {
            return String.join("|", noProxy.stream().map(item -> item.startsWith(".") ? "*" + item : item).toList());
        }

        private static String value(String key) { return System.getenv().getOrDefault(key, "").trim(); }

        private static List<String> parseNoProxy(String raw) {
            List<String> result = new ArrayList<>(List.of("localhost", "127.0.0.1", "::1"));
            Arrays.stream(raw.split(","))
                    .map(String::trim).map(v -> v.toLowerCase(Locale.ROOT))
                    .filter(v -> !v.isBlank() && !result.contains(v)).forEach(result::add);
            return List.copyOf(result);
        }
    }

    private static final class Selector extends ProxySelector {
        private final Config config;
        private final Proxy proxy;

        private Selector(Config config) {
            this.config = config;
            this.proxy = new Proxy(config.type == Type.HTTP ? Proxy.Type.HTTP : Proxy.Type.SOCKS,
                    InetSocketAddress.createUnresolved(config.host, config.port));
        }

        @Override public List<Proxy> select(URI uri) {
            if (uri == null || bypasses(uri.getHost())) return List.of(Proxy.NO_PROXY);
            return List.of(proxy);
        }

        @Override public void connectFailed(URI uri, java.net.SocketAddress address, java.io.IOException failure) {
            // The caller receives the connection failure and surfaces it in the UI.
        }

        private boolean bypasses(String host) {
            if (host == null || host.isBlank()) return true;
            String normalized = host.toLowerCase(Locale.ROOT);
            return config.noProxy.stream().anyMatch(pattern -> {
                if (pattern.equals("*")) return true;
                String value = pattern.startsWith(".") ? pattern.substring(1) : pattern;
                return normalized.equals(value) || normalized.endsWith("." + value);
            });
        }
    }
}
