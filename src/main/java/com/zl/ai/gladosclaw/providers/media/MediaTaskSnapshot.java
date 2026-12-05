package com.zl.ai.gladosclaw.providers.media;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.Data;

/** Durable recovery information. No credentials or source media bytes. */
@Data
public class MediaTaskSnapshot {
    private MediaAdapterBinding binding;
    private String provider;
    private String apiBase;
    private String model;
    private String requestId;
    private JsonNode task;
}
