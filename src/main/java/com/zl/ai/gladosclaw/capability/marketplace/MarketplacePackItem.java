package com.zl.ai.gladosclaw.capability.marketplace;

import java.util.List;

/** Normalized capability-pack metadata from a configured marketplace registry. */
public record MarketplacePackItem(
        String id,
        String version,
        String name,
        String description,
        String downloadUrl,
        List<String> tags,
        String kind,
        String source,
        String checksum) {

    public MarketplacePackItem {
        tags = tags == null ? List.of() : List.copyOf(tags);
    }

    public MarketplacePackItem(String id, String version, String name, String description,
                               String downloadUrl, List<String> tags, String kind, String source) {
        this(id, version, name, description, downloadUrl, tags, kind, source, "");
    }

    public static MarketplacePackItem of(String id, String version, String name,
                                         String description, String downloadUrl,
                                         List<String> tags, String source) {
        return new MarketplacePackItem(id, version, name, description,
                downloadUrl, tags, "packs", source);
    }
}
