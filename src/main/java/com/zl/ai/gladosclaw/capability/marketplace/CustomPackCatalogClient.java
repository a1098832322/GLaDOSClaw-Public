package com.zl.ai.gladosclaw.capability.marketplace;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.web.RemoteUrlValidator;
import com.zl.ai.gladosclaw.web.SafeHttpFetcher;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** A same-origin, explicitly typed custom registry for capability-pack archives. */
public final class CustomPackCatalogClient implements CatalogClient {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long MAX_REGISTRY_BYTES = 2L * 1024 * 1024;
    private static final long MAX_ARCHIVE_BYTES = 50L * 1024 * 1024;
    private static final Set<String> PACK_KINDS = Set.of("packs", "capability-pack", "pack");

    private final URI registryUri;

    public CustomPackCatalogClient(String registryUrl) throws IOException {
        this.registryUri = RemoteUrlValidator.requireResolvableUrl(registryUrl);
    }

    @Override
    public List<MarketplacePackItem> list(String query) throws IOException {
        SafeHttpFetcher.Result response = SafeHttpFetcher.execute(
                registryUri.toString(), registryUri.toString(), "GET", null, MAX_REGISTRY_BYTES);
        requireSuccess(response, "注册表");
        JsonNode root;
        try {
            root = MAPPER.readTree(new String(response.body(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IOException("自定义能力包注册表不是有效 JSON", e);
        }
        JsonNode entries = registryEntries(root);
        if (entries == null) {
            throw new IOException("自定义注册表必须是数组，或含 skills/packs/items 数组的对象");
        }
        List<MarketplacePackItem> result = new ArrayList<>();
        for (JsonNode node : entries) {
            if (!isPack(node)) continue;
            MarketplacePackItem item = toItem(node);
            if (item.id() != null && !item.id().isBlank() && matches(item, query)) result.add(item);
        }
        return List.copyOf(result);
    }

    @Override
    public MarketplacePackItem get(String id) throws IOException {
        for (MarketplacePackItem item : list(null)) {
            if (item.id().equals(id)) return item;
        }
        throw new IOException("自定义市场不存在能力包：" + id);
    }

    @Override
    public Path download(MarketplacePackItem item) throws IOException {
        if (item == null || item.downloadUrl() == null || item.downloadUrl().isBlank()) {
            throw new IOException("能力包下载地址为空");
        }
        final URI target;
        try {
            target = registryUri.resolve(item.downloadUrl()).normalize();
        } catch (IllegalArgumentException e) {
            throw new IOException("能力包下载地址无效", e);
        }
        RemoteUrlValidator.requireSameOrigin(registryUri.toString(), target.toString());
        SafeHttpFetcher.Result response = SafeHttpFetcher.execute(
                registryUri.toString(), target.toString(), "GET", null, MAX_ARCHIVE_BYTES);
        requireSuccess(response, "安装包");
        Path archive = Files.createTempFile("glados-custom-pack-", ".zip");
        boolean completed = false;
        try {
            Files.write(archive, response.body(), StandardOpenOption.TRUNCATE_EXISTING);
            completed = true;
            return archive;
        } finally {
            if (!completed) Files.deleteIfExists(archive);
        }
    }

    private static void requireSuccess(SafeHttpFetcher.Result response, String label) throws IOException {
        if (response.status() < 200 || response.status() >= 300) {
            throw new IOException("自定义能力包" + label + "请求失败，HTTP " + response.status());
        }
    }

    private static JsonNode registryEntries(JsonNode root) {
        if (root != null && root.isArray()) return root;
        if (root == null || !root.isObject()) return null;
        for (String field : List.of("skills", "packs", "items")) {
            JsonNode value = root.get(field);
            if (value != null && value.isArray()) return value;
        }
        return null;
    }

    private static boolean isPack(JsonNode node) {
        if (node == null || !node.isObject()) return false;
        for (String field : List.of("kind", "type")) {
            JsonNode value = node.get(field);
            if (value != null && value.isTextual()
                    && PACK_KINDS.contains(value.asText().trim().toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private MarketplacePackItem toItem(JsonNode node) {
        String rawDownloadUrl = text(node, "downloadUrl");
        String downloadUrl = rawDownloadUrl;
        if (!rawDownloadUrl.isBlank()) {
            try {
                downloadUrl = registryUri.resolve(rawDownloadUrl).normalize().toString();
            } catch (IllegalArgumentException e) {
                downloadUrl = rawDownloadUrl;
            }
        }
        List<String> tags = new ArrayList<>();
        JsonNode tagNodes = node.get("tags");
        if (tagNodes != null && tagNodes.isArray()) {
            for (JsonNode tag : tagNodes) if (tag.isTextual()) tags.add(tag.asText());
        }
        return new MarketplacePackItem(text(node, "id"), text(node, "version"),
                text(node, "name"), text(node, "description"), downloadUrl,
                tags, "packs", "custom");
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isValueNode() ? value.asText("") : "";
    }

    private static boolean matches(MarketplacePackItem item, String query) {
        if (query == null || query.isBlank()) return true;
        String haystack = String.join(" ", item.id(), item.name(), item.description(),
                String.join(" ", item.tags())).toLowerCase(Locale.ROOT);
        return haystack.contains(query.trim().toLowerCase(Locale.ROOT));
    }
}
