package com.zl.ai.gladosclaw.providers;

import java.util.List;

/** Evidence from one physical response; null counts mean that the provider did not report them. */
public record CacheUsage(Status cacheStatus, Integer cachedInputTokens, Integer uncachedInputTokens,
                         Integer cacheCreationInputTokens, Integer cacheTotalInputTokens,
                         List<String> rawFieldPaths, SourceType sourceType, boolean usageParseError) {
    public enum Status { HIT, MISS, UNKNOWN }
    public enum SourceType { PROVIDER_USAGE, SDK_USAGE, ESTIMATED, NONE }

    public CacheUsage {
        rawFieldPaths = rawFieldPaths == null ? List.of() : List.copyOf(rawFieldPaths);
    }

    public static CacheUsage unknown() {
        return new CacheUsage(Status.UNKNOWN, null, null, null, null, List.of(), SourceType.NONE, false);
    }
}
