package com.zl.ai.gladosclaw.capability.marketplace;

import com.zl.ai.gladosclaw.marketplace.ClawHubClient;
import com.zl.ai.gladosclaw.marketplace.MarketplaceItem;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Catalog adapter; ClawHubClient retains checksum verification during download. */
public final class ClawHubPackCatalogClient implements CatalogClient {
    public static final String KIND = "packs";
    private final ClawHubClient client;

    public ClawHubPackCatalogClient(ClawHubClient client) {
        this.client = client;
    }

    @Override
    public List<MarketplacePackItem> list(String query) throws IOException {
        List<MarketplacePackItem> result = new ArrayList<>();
        for (MarketplaceItem item : client.list(KIND, query)) result.add(toPack(item));
        return List.copyOf(result);
    }

    @Override
    public MarketplacePackItem get(String id) throws IOException {
        return toPack(client.get(KIND, id));
    }

    @Override
    public Path download(MarketplacePackItem item) throws IOException {
        if (item == null) throw new IOException("能力包条目为空");
        MarketplaceItem source = new MarketplaceItem();
        source.setKind(KIND);
        source.setId(item.id());
        source.setVersion(item.version());
        source.setName(item.name());
        source.setDescription(item.description());
        source.setDownloadUrl(item.downloadUrl());
        source.setSource(item.source());
        source.setTags(item.tags());
        // Preserve the registry checksum for ClawHubClient's integrity verification.
        source.setChecksum(item.checksum());
        return client.download(source);
    }

    private static MarketplacePackItem toPack(MarketplaceItem item) {
        return new MarketplacePackItem(item.getId(), item.getVersion(), item.getName(),
                item.getDescription(), item.getDownloadUrl(), item.getTags(), KIND,
                "clawhub", item.getChecksum());
    }
}
