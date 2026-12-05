package com.zl.ai.gladosclaw.marketplace;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.net.ProxySupport;
import com.zl.ai.gladosclaw.web.RemoteUrlValidator;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Client for the ClawHub-compatible registry API.
 *
 * The registry has changed field names between deployments, so responses are
 * normalized here instead of leaking API-specific JSON into the handlers.
 */
public class ClawHubClient {
    @FunctionalInterface
    public interface DownloadProgress {
        void onProgress(long downloadedBytes, long totalBytes) throws IOException;
    }
    public static final String DEFAULT_BASE_URL = "https://clawhub.ai";
    private static final long MAX_DOWNLOAD_BYTES = 100L * 1024 * 1024;
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("marketplace");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String baseUrl;
    private final OkHttpClient httpClient;

    public ClawHubClient() {
        this(DEFAULT_BASE_URL);
    }

    public ClawHubClient(String baseUrl) {
        String value = baseUrl == null || baseUrl.isBlank() ? DEFAULT_BASE_URL : baseUrl.trim();
        this.baseUrl = value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
        this.httpClient = ProxySupport.apply(new OkHttpClient.Builder())
                .connectTimeout(Duration.ofSeconds(60))
                .readTimeout(Duration.ofSeconds(60))
                .callTimeout(Duration.ofSeconds(90))
                .followRedirects(false)
                .build();
    }

    public List<MarketplaceItem> list(String kind, String query) throws IOException {
        String path = isPluginKind(kind) ? "/api/v1/plugins" : "packs".equals(kind) ? "/api/v1/packs" : "/api/v1/skills";
        JsonNode root;
        boolean pluginEndpointResponse = false;
        if (query != null && !query.isBlank()) {
            if (isPluginKind(kind)) {
                try {
                    // Prefer the dedicated plugin feed.  The global search
                    // response often contains skill-shaped records without a
                    // top-level type field, which must not be treated as
                    // plugins.
                    root = getPluginFeedJson(query);
                    pluginEndpointResponse = hasArray(root, "plugins", "items", "data", "results");
                } catch (IOException pluginEndpointFailure) {
                    root = getJson(baseUrl + "/api/v1/search?q=" + encode(query.trim()));
                }
            } else {
                try {
                    // ClawHub search is a registry-wide search endpoint; using
                    // it avoids filtering only the first page returned by
                    // /skills.
                    root = getJson(baseUrl + "/api/v1/search?q=" + encode(query.trim()));
                } catch (IOException searchEndpointFailure) {
                    root = getListJson(path, query);
                }
            }
        } else {
            root = getListJson(path, null);
            pluginEndpointResponse = isPluginKind(kind)
                    && hasArray(root, "plugins", "items", "data", "results");
        }
        if (root == null) throw new IOException("ClawHub API 返回空响应");
        if (query != null && !query.isBlank()) {
            logger.info("ClawHub search response", Map.of(
                    "query", query,
                    "keys", describeKeys(root),
                    "preview", preview(root)
            ));
        }
        JsonNode array = findArray(root, kind);
        List<MarketplaceItem> result = new ArrayList<>();
        if (array != null) {
            for (JsonNode node : array) {
                if (isPluginKind(kind) && !pluginEndpointResponse && !isPluginNode(node)) continue;
                MarketplaceItem item = normalize(node, kind);
                if (!(isPluginKind(kind) && pluginEndpointResponse)) {
                    enrichSearchItem(item, kind);
                }
                if (item.getId() != null && !item.getId().isBlank()
                        && matchesQuery(item, query)) result.add(item);
            }
        } else if (root.isObject()) {
            MarketplaceItem item = normalize(root, kind);
            enrichSearchItem(item, kind);
            if (item.getId() != null && !item.getId().isBlank()
                    && matchesQuery(item, query)) result.add(item);
        }
        return result;
    }

    private JsonNode getListJson(String path, String query) throws IOException {
        HttpUrl.Builder builder = HttpUrl.parse(baseUrl + path).newBuilder();
        if (query != null && !query.isBlank()) {
            builder.addQueryParameter("q", query.trim());
            builder.addQueryParameter("search", query.trim());
        }
        try {
            return getJson(builder.build().toString());
        } catch (IOException pluginEndpointFailure) {
            // Some compatible registries publish plugins in the common
            // skills feed with type=plugin instead of /api/v1/plugins.
            if (!(path.equals("/api/v1/plugins"))) throw pluginEndpointFailure;
            HttpUrl.Builder fallback = HttpUrl.parse(baseUrl + "/api/v1/skills").newBuilder();
            if (query != null && !query.isBlank()) fallback.addQueryParameter("q", query.trim());
            return getJson(fallback.build().toString());
        }
    }

    /** Fetches the dedicated plugin feed without falling back to the skills feed. */
    private JsonNode getPluginFeedJson(String query) throws IOException {
        HttpUrl.Builder builder = HttpUrl.parse(baseUrl + "/api/v1/plugins").newBuilder();
        if (query != null && !query.isBlank()) {
            builder.addQueryParameter("q", query.trim());
            builder.addQueryParameter("search", query.trim());
        }
        return getJson(builder.build().toString());
    }

    private boolean isPluginKind(String kind) {
        return "plugin".equals(kind) || "plugins".equals(kind);
    }

    private boolean hasArray(JsonNode root, String... fields) {
        return findArray(root, List.of(fields), 0) != null;
    }

    private String encode(String value) {
        return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20");
    }

    public MarketplaceItem get(String kind, String id) throws IOException {
        String resource = "plugin".equals(kind) || "plugins".equals(kind) ? "plugins" : "skills";
        String encoded = java.net.URLEncoder.encode(id, java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20");
        try {
            String detailUrl = baseUrl + "/api/v1/" + resource + "/" + encoded;
            JsonNode root = getJson(detailUrl);
            logger.info("ClawHub item detail response", Map.of(
                    "url", detailUrl,
                    "keys", describeKeys(root),
                    "preview", preview(root)
            ));
            // Keep the complete detail response: ClawHub places the skill
            // object and latestVersion beside each other at the top level.
            // Unwrapping to `skill` alone loses the version/artifact data.
            MarketplaceItem result = normalize(root, kind);
            if (result.getId() == null || result.getId().isBlank()) result.setId(id);
            if (result.getName() == null || result.getName().isBlank()) result.setName(id);
            logger.info("ClawHub item metadata resolved", Map.of(
                    "kind", safeLogValue(kind),
                    "id", safeLogValue(result.getId()),
                    "version", safeLogValue(result.getVersion()),
                    "downloadUrl", safeLogValue(result.getDownloadUrl())
            ));
            return result;
        } catch (IOException notFoundOrUnsupported) {
            logger.warn("ClawHub item detail lookup failed, falling back to search", Map.of(
                    "kind", safeLogValue(kind),
                    "id", safeLogValue(id),
                    "error", safeLogValue(notFoundOrUnsupported.getMessage())
            ));
            for (MarketplaceItem item : list(kind, id)) {
                if (id.equals(item.getId()) || id.equals(item.getName())) {
                    logger.info("ClawHub fallback item metadata resolved", Map.of(
                            "kind", safeLogValue(kind),
                            "id", safeLogValue(item.getId()),
                            "version", safeLogValue(item.getVersion()),
                            "downloadUrl", safeLogValue(item.getDownloadUrl())
                    ));
                    return item;
                }
            }
            throw notFoundOrUnsupported;
        }
    }

    /** Downloads an artifact and returns a temporary file. */
    public Path download(MarketplaceItem item) throws IOException {
        return download(item, null);
    }

    /** Downloads an artifact and reports throttled byte progress when a callback is supplied. */
    public Path download(MarketplaceItem item, DownloadProgress progress) throws IOException {
        String metadataDownloadUrl = item.getDownloadUrl();
        String url = metadataDownloadUrl;
        String urlSource;
        if (url == null || url.isBlank()) {
            // 第三方条目（如 skills-sh）没有市场托管包，构造默认下载地址只会 404。
            // 在发起注定失败的请求前给出明确、可行动的提示。
            if (item.isExternal()) {
                throw new IOException("该条目由第三方来源「" + item.getSource()
                        + "」托管，当前市场不提供其打包下载，暂不支持安装。"
                        + "可尝试直接访问该来源获取。");
            }
            urlSource = "constructed-default-download-endpoint";
            // Official ClawHub skill archives use the shared download route:
            // GET /api/v1/download?slug=<slug>&version=<version>.
            // /api/v1/skills/<slug>/download returns 404.
            if ("packs".equals(item.getKind())) {
                url = baseUrl + "/api/v1/packs/" + encode(item.getId()) + "/download";
                if (item.getVersion() != null && !item.getVersion().isBlank()) url += "?version=" + encode(item.getVersion());
            } else if ("plugin".equals(item.getKind()) || "plugins".equals(item.getKind())) {
                url = baseUrl + "/api/v1/packages/" + encode(item.getId()) + "/download";
                if (item.getVersion() != null && !item.getVersion().isBlank()) {
                    url += "?version=" + encode(item.getVersion());
                }
            } else {
                url = baseUrl + "/api/v1/download?slug=" + encode(item.getId());
                if (item.getVersion() != null && !item.getVersion().isBlank()) {
                    url += "&version=" + encode(item.getVersion());
                }
            }
        } else {
            urlSource = "metadata";
            url = resolveUrl(url);
        }
        logger.info("ClawHub download request", Map.of(
                "kind", safeLogValue(item.getKind()),
                "id", safeLogValue(item.getId()),
                "version", safeLogValue(item.getVersion()),
                "urlSource", urlSource,
                "metadataDownloadUrl", safeLogValue(metadataDownloadUrl),
                "url", url
        ));
        validateDownloadUrl(url);

        Request request = new Request.Builder().url(url).get().build();
        try (Response response = httpClient.newCall(request).execute()) {
            if (response.code() >= 300 && response.code() < 400) {
                String location = response.header("Location");
                if (location == null) throw new IOException("ClawHub 下载重定向缺少 Location");
                String redirectUrl = resolveUrl(location);
                logger.info("ClawHub download redirect", Map.of(
                        "id", safeLogValue(item.getId()),
                        "from", url,
                        "to", redirectUrl
                ));
                validateDownloadUrl(redirectUrl);
                request = request.newBuilder().url(redirectUrl).build();
                try (Response redirected = httpClient.newCall(request).execute()) {
                    return saveResponse(redirected, item, progress);
                }
            }
            return saveResponse(response, item, progress);
        }
    }

    private Path saveResponse(Response response, MarketplaceItem item, DownloadProgress progress) throws IOException {
        if (!response.isSuccessful()) throw new IOException("ClawHub 下载失败，HTTP " + response.code());
        if (response.body() == null) throw new IOException("ClawHub 下载返回空响应");
        long length = response.body().contentLength();
        if (length > MAX_DOWNLOAD_BYTES) throw new IOException("ClawHub 安装包超过 100MB 限制");
        Path file = Files.createTempFile("glados-clawhub-", ".zip");
        long total = 0;
        long lastReportedBytes = 0;
        long lastReportedAt = 0;
        boolean completed = false;
        try {
            try (InputStream input = response.body().byteStream(); OutputStream output = Files.newOutputStream(file)) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) >= 0) {
                    total += count;
                    if (total > MAX_DOWNLOAD_BYTES) throw new IOException("ClawHub 安装包超过 100MB 限制");
                    output.write(buffer, 0, count);
                    long now = System.currentTimeMillis();
                    if (progress != null && (total - lastReportedBytes >= 256 * 1024
                            || now - lastReportedAt >= 200)) {
                        progress.onProgress(total, length);
                        lastReportedBytes = total;
                        lastReportedAt = now;
                    }
                }
                if (progress != null) progress.onProgress(total, length);
            }
            verifyChecksum(file, item.getChecksum());
            completed = true;
        } finally {
            if (!completed) Files.deleteIfExists(file);
        }
        logger.info("ClawHub artifact downloaded", Map.of("kind", item.getKind(), "id", item.getId(), "bytes", total));
        return file;
    }

    private void verifyChecksum(Path file, String checksum) throws IOException {
        if (checksum == null || checksum.isBlank()) return;
        String expected = checksum.trim().toLowerCase();
        int separator = expected.indexOf(':');
        if (separator >= 0) expected = expected.substring(separator + 1);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream input = Files.newInputStream(file)) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) >= 0) digest.update(buffer, 0, count);
            }
            StringBuilder actual = new StringBuilder();
            for (byte value : digest.digest()) actual.append(String.format("%02x", value));
            if (!actual.toString().equals(expected)) {
                Files.deleteIfExists(file);
                throw new IOException("ClawHub 安装包校验失败");
            }
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("当前运行环境不支持 SHA-256", e);
        }
    }

    private String safeLogValue(String value) {
        return value == null ? "" : value;
    }

    private JsonNode getJson(String url) throws IOException {
        Request request = new Request.Builder().url(url).get()
                .header("Accept", "application/json").build();
        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) throw new IOException("ClawHub API 请求失败，HTTP " + response.code());
            if (response.body() == null) throw new IOException("ClawHub API 返回空响应");
            return MAPPER.readTree(response.body().string());
        }
    }

    private JsonNode findArray(JsonNode root, String kind) {
        String plural = ("plugin".equals(kind) || "plugins".equals(kind)) ? "plugins" : "skills";
        return findArray(root, List.of("items", "data", plural, "skills", "plugins", "results"), 0);
    }

    /** Finds an array through the bounded response wrappers used by registries. */
    private JsonNode findArray(JsonNode root, List<String> fields, int depth) {
        if (root == null) return null;
        if (root.isArray()) return root;
        if (!root.isObject()) return null;

        for (String field : fields) {
            JsonNode value = root.get(field);
            if (value != null && value.isArray()) return value;
        }

        // Compatible registries commonly wrap the feed as data.items or
        // response.data.items. Keep recursion bounded and only traverse known
        // envelope fields so metadata arrays are not mistaken for records.
        if (depth >= 3) return null;
        for (String wrapper : List.of("data", "result", "response", "payload")) {
            JsonNode nested = root.get(wrapper);
            JsonNode found = findArray(nested, fields, depth + 1);
            if (found != null) return found;
        }
        return null;
    }

    private boolean isPluginNode(JsonNode node) {
        if (node == null) return false;
        for (String field : List.of("type", "kind", "category")) {
            JsonNode value = node.get(field);
            if (value != null && "plugin".equalsIgnoreCase(value.asText())) return true;
        }
        for (String path : List.of("plugin", "native.plugin", "metadata.plugin", "install.plugin")) {
            JsonNode value = node;
            for (String part : path.split("\\.")) value = value == null ? null : value.get(part);
            if (value != null && value.isBoolean() && value.asBoolean()) return true;
            if (value != null && value.isObject()
                    && (value.has("type") || value.has("kind") || value.has("name")
                    || value.has("id") || value.has("slug"))) return true;
        }
        JsonNode plugin = node.get("plugin");
        return plugin != null && plugin.isBoolean() && plugin.asBoolean();
    }

    /**
     * Search results do not always contain the semantic version.  ClawHub's
     * search response commonly contains only latestVersionId, while the
     * actual version is exposed by the item detail endpoint.  Fill only
     * missing fields so a search still works when a compatible registry does
     * not implement the detail endpoint.
     */
    private void enrichSearchItem(MarketplaceItem item, String kind) {
        if (item == null || item.getId() == null || item.getId().isBlank()) return;
        if (!isBlank(item.getVersion()) && !isBlank(item.getAuthor())
                && !isBlank(item.getDescription())) return;

        String resource = "plugin".equals(kind) || "plugins".equals(kind) ? "plugins" : "skills";
        String detailUrl = baseUrl + "/api/v1/" + resource + "/" + encode(item.getId());
        try {
            JsonNode detailRoot = getJson(detailUrl);
            MarketplaceItem detail = normalize(detailRoot, kind);
            copyIfBlank(item, detail);
        } catch (IOException ignored) {
            // Search results remain usable with the fields returned by search.
            logger.debug("ClawHub search item detail lookup skipped", Map.of(
                    "kind", safeLogValue(kind),
                    "id", safeLogValue(item.getId())
            ));
        }
    }

    private void copyIfBlank(MarketplaceItem target, MarketplaceItem source) {
        if (source == null) return;
        if (isBlank(target.getName())) target.setName(source.getName());
        if (isBlank(target.getVersion())) target.setVersion(source.getVersion());
        if (isBlank(target.getDescription())) target.setDescription(source.getDescription());
        if (isBlank(target.getAuthor())) target.setAuthor(source.getAuthor());
        if (isBlank(target.getDownloadUrl())) target.setDownloadUrl(source.getDownloadUrl());
        if (isBlank(target.getChecksum())) target.setChecksum(source.getChecksum());
        if (target.getTags().isEmpty() && !source.getTags().isEmpty()) target.setTags(source.getTags());
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * ClawHub-compatible deployments do not all honor q/search consistently.
     * Apply a second, deterministic filter so the UI never displays unrelated
     * records when a keyword is present.
     */
    private boolean matchesQuery(MarketplaceItem item, String query) {
        if (query == null || query.isBlank()) return true;
        String searchable = String.join(" ",
                safe(item.getId()), safe(item.getName()), safe(item.getDescription()),
                safe(item.getAuthor()), item.getTags() == null ? "" : String.join(" ", item.getTags()))
                .toLowerCase(Locale.ROOT);
        return java.util.Arrays.stream(query.trim().toLowerCase(Locale.ROOT).split("\\s+"))
                .anyMatch(searchable::contains);
    }

    private String safe(String value) {
        return value == null ? "" : value;
    }

    private boolean contains(String value, String needle) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(needle);
    }

    private MarketplaceItem normalize(JsonNode node, String kind) {
        MarketplaceItem item = new MarketplaceItem();
        item.setKind(kind);
        String reference = firstText(node, "install.reference", "reference");
        item.setId(firstNonBlank(
                firstText(node, "slug", "skill.slug", "native.skill.slug"),
                lastReferenceSegment(reference),
                firstText(node, "id", "name", "skill.id", "skill.name", "skill.displayName", "plugin")));
        item.setName(firstText(node, "name", "displayName", "title", "slug", "id",
                "skill.name", "skill.displayName", "skill.slug", "native.skill.displayName",
                "native.skill.slug"));
        item.setVersion(firstText(node, "version", "latestVersion", "latestVersion.version",
                "latestVersion.number", "latest_version", "latest_version.version",
                "latest.version", "release.version", "skill.version", "native.skill.version"));
        item.setDescription(firstText(node, "description", "summary", "details",
                "skill.description", "skill.summary", "native.skill.description", "native.skill.summary"));
        item.setAuthor(firstText(node, "author", "publisher", "owner", "user.name",
                "skill.author", "owner.displayName", "owner.handle", "ownerHandle",
                "native.owner.displayName", "native.owner.handle", "native.skill.author"));
        // 来源区分 native（clawhub 原生托管）与第三方（skills-sh 等）。
        // native 条目带 native 对象且 install.kind=clawhub；第三方条目仅由搜索暴露。
        item.setSource(firstNonBlank(firstText(node, "source", "install.kind"), "clawhub"));
        item.setDownloadUrl(firstText(node, "downloadUrl", "download_url", "archiveUrl", "archive_url",
                "zipUrl", "zip_url", "tarballUrl", "tarball_url", "url", "href", "download",
                "archive", "artifact",
                "download.url", "download.href", "download.downloadUrl", "archive.url", "archive.href",
                "artifact.url", "artifact.href", "latest.downloadUrl", "latest.download_url",
                "latest.url", "latest.href", "latest.archiveUrl", "latestVersion.downloadUrl",
                "latestVersion.download_url", "latestVersion.url", "latestVersion.href",
                "latestVersion.download", "latest_version.downloadUrl", "latest_version.download_url",
                "latest_version.url", "latest_version.href", "latest_version.download",
                "release.downloadUrl", "release.url"));
        if (item.getVersion().isBlank()) {
            item.setVersion(firstTextRecursive(node, Set.of("version", "latestVersion", "latest_version")));
        }
        if (item.getDownloadUrl().isBlank()) {
            item.setDownloadUrl(firstTextRecursive(node, Set.of(
                    "downloadUrl", "download_url", "archiveUrl", "archive_url", "zipUrl", "zip_url",
                    "tarballUrl", "tarball_url", "url", "href")));
        }
        item.setChecksum(firstText(node, "sha256", "checksum", "integrity", "latest.sha256"));
        JsonNode tags = node == null ? null : node.get("tags");
        if (tags != null && tags.isArray()) {
            List<String> values = new ArrayList<>();
            for (JsonNode tag : tags) if (tag.isValueNode()) values.add(tag.asText());
            item.setTags(values);
        }
        return item;
    }

    private String firstNonBlank(String... values) {
        for (String value : values) if (!isBlank(value)) return value;
        return "";
    }

    private String lastReferenceSegment(String reference) {
        if (isBlank(reference)) return "";
        String value = reference.trim();
        int slash = Math.max(value.lastIndexOf('/'), value.lastIndexOf('\\'));
        return slash >= 0 && slash + 1 < value.length() ? value.substring(slash + 1) : value;
    }

    /** Extracts the resource object used by different ClawHub deployments. */
    private JsonNode unwrapResource(JsonNode root) {
        if (root == null || !root.isObject()) return root;
        for (String field : List.of("item", "skill", "plugin", "data")) {
            JsonNode nested = root.get(field);
            if (nested != null && nested.isObject()) return unwrapResource(nested);
        }
        return root;
    }

    private String firstText(JsonNode node, String... paths) {
        if (node == null) return "";
        for (String path : paths) {
            JsonNode value = node;
            for (String part : path.split("\\.")) value = value == null ? null : value.get(part);
            if (value != null && value.isValueNode() && !value.asText().isBlank()) return value.asText();
        }
        return "";
    }

    private String firstTextRecursive(JsonNode node, Set<String> keys) {
        String value = findTextByKey(node, keys);
        return value == null ? "" : value;
    }

    private String findTextByKey(JsonNode node, Set<String> keys) {
        if (node == null) return null;
        if (node.isObject()) {
            var fields = node.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                if (keys.contains(entry.getKey()) && entry.getValue().isValueNode()
                        && !entry.getValue().asText().isBlank()) {
                    return entry.getValue().asText();
                }
                String nested = findTextByKey(entry.getValue(), keys);
                if (nested != null) return nested;
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                String nested = findTextByKey(child, keys);
                if (nested != null) return nested;
            }
        }
        return null;
    }

    private String describeKeys(JsonNode node) {
        if (node == null || !node.isObject()) return node == null ? "null" : node.getNodeType().name();
        Set<String> keys = new HashSet<>();
        node.fieldNames().forEachRemaining(keys::add);
        return keys.toString();
    }

    private String preview(JsonNode node) {
        if (node == null) return "null";
        String value = node.toString();
        return value.length() <= 1500 ? value : value.substring(0, 1500) + "...";
    }

    private String resolveUrl(String url) {
        return URI.create(baseUrl).resolve(url).toString();
    }

    private void validateDownloadUrl(String url) throws IOException {
        URI base = URI.create(baseUrl);
        if ("https".equalsIgnoreCase(base.getScheme())) {
            RemoteUrlValidator.requireSameHttpsOrigin(baseUrl, url);
        } else {
            // Explicitly configured local/test registries may use HTTP, but
            // artifacts must still remain on the exact same origin.
            RemoteUrlValidator.requireSameOrigin(baseUrl, url);
        }
    }
}
