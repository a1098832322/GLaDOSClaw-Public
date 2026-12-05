package com.zl.ai.gladosclaw.capability.marketplace;

import com.zl.ai.gladosclaw.config.Config;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PackMarketplaceServiceTest {
    @TempDir Path temp;

    @Test
    void fakeCatalogPreservesMarketSourceAndCleansDownload() throws Exception {
        Path localRoot = temp.resolve("packs");
        Path downloaded = CapabilityPackArchiveTest.packZip(temp.resolve("catalog.zip"),
                "catalog-real-id", "published", "");
        MarketplacePackItem advertised = MarketplacePackItem.of("untrusted-item-id", "1.0.0",
                "Catalog", "", "unused.zip", List.of(), "custom");
        FakeCatalog catalog = new FakeCatalog(advertised, downloaded);
        PackMarketplaceService service = new PackMarketplaceService(new Config(), localRoot, catalog);
        assertEquals(advertised, service.search("anything").get(0));
        PackMarketplaceService.InstallResult result = service.installDraft(advertised, true);
        assertEquals("catalog-real-id", result.id());
        assertEquals("custom", result.marketSource());
        assertEquals("draft", result.status());
        assertFalse(Files.exists(downloaded));
        assertEquals(1, catalog.downloads);
    }

    private static final class FakeCatalog implements CatalogClient {
        private final MarketplacePackItem item;
        private final Path archive;
        private int downloads;

        private FakeCatalog(MarketplacePackItem item, Path archive) {
            this.item = item;
            this.archive = archive;
        }

        @Override public List<MarketplacePackItem> list(String query) { return List.of(item); }
        @Override public MarketplacePackItem get(String id) { return item; }
        @Override public Path download(MarketplacePackItem requested) {
            downloads++;
            assertEquals(item, requested);
            return archive;
        }
    }
}
