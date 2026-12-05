package com.zl.ai.gladosclaw.providers;

public record ProtocolCapabilities(boolean functionTools, boolean vision,
                                   boolean reasoningSummary, boolean previousResponseId,
                                   boolean streamCursorResume) { }
