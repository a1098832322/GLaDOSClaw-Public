package com.zl.ai.gladosclaw.providers;

import java.util.OptionalInt;

/** Optional provider capability exposing a window learned from provider metadata. */
public interface ContextWindowAware {
    OptionalInt getKnownContextWindow(String model);
}
