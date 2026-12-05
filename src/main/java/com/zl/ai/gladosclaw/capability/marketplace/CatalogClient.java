package com.zl.ai.gladosclaw.capability.marketplace;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/** Registry operations needed by the capability-pack marketplace. */
public interface CatalogClient {
    List<MarketplacePackItem> list(String query) throws IOException;

    MarketplacePackItem get(String id) throws IOException;

    /** Returns a newly-created temporary archive; the caller must delete it. */
    Path download(MarketplacePackItem item) throws IOException;
}
