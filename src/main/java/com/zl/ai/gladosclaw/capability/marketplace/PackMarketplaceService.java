package com.zl.ai.gladosclaw.capability.marketplace;

import com.zl.ai.gladosclaw.capability.CapabilityPack;
import com.zl.ai.gladosclaw.capability.CapabilityPackService;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.marketplace.ClawHubClient;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/** Coordinates explicit-confirmation marketplace installation and pack export. */
public final class PackMarketplaceService {
    private final Config config;
    private final Path localRoot;
    private final CatalogClient catalog;
    private final CapabilityPackArchive archive;

    public PackMarketplaceService(Config config, CapabilityPackService packs) {
        this(config, Objects.requireNonNull(packs, "packs").getLocalRoot());
    }

    public PackMarketplaceService(Config config, Path localRoot) {
        this(config, localRoot, null);
    }

    /** Testable integration seam; no archive/network work is done until a method is called. */
    public PackMarketplaceService(Config config, Path localRoot, CatalogClient catalog) {
        this.config = Objects.requireNonNull(config, "config");
        this.localRoot = Objects.requireNonNull(localRoot, "localRoot").toAbsolutePath().normalize();
        this.catalog = catalog;
        this.archive = new CapabilityPackArchive(this.localRoot);
    }

    public List<MarketplacePackItem> list() throws IOException {
        return list(null);
    }

    public List<MarketplacePackItem> list(String query) throws IOException {
        return catalog().list(query);
    }

    public List<MarketplacePackItem> search(String query) throws IOException {
        return list(query);
    }

    public Optional<MarketplacePackItem> get(String id) throws IOException {
        return Optional.of(catalog().get(id));
    }

    /** Downloads and installs only after explicit confirmation; never reloads the pack registry. */
    public synchronized InstallResult installDraft(MarketplacePackItem item, boolean confirmed)
            throws IOException {
        if (!confirmed) throw new IllegalArgumentException("安装市场能力包需要明确确认");
        if (item == null) throw new IllegalArgumentException("市场能力包条目不能为空");
        Path downloaded = null;
        try {
            downloaded = catalog().download(item);
            if (downloaded == null) throw new IOException("市场未返回能力包安装文件");
            CapabilityPack.Loaded installed = archive.installDraft(downloaded);
            return new InstallResult(installed.manifest().getId(), installed.root(), "draft",
                    "local", item.source());
        } finally {
            if (downloaded != null) Files.deleteIfExists(downloaded);
        }
    }

    public void exportZip(String id, OutputStream output) throws IOException {
        archive.exportZip(id, output);
    }

    private CatalogClient catalog() throws IOException {
        if (catalog != null) return catalog;
        String source = config.getMarketplace().getSource();
        if ("custom".equals(source == null ? "" : source.toLowerCase(Locale.ROOT))) {
            String configured = config.getMarketplace().getCustomUrl();
            if (configured == null || configured.isBlank()) {
                configured = new com.zl.ai.gladosclaw.skills.MarketplaceConfigManager(config.getWorkspacePath())
                        .getConfiguredMarketplaceUrl();
            }
            return new CustomPackCatalogClient(configured);
        }
        return new ClawHubPackCatalogClient(new ClawHubClient());
    }

    public record InstallResult(String id, Path path, String status, String source, String marketSource) {
        public InstallResult {
            status = "draft";
            source = "local";
        }
    }
}
