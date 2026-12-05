package com.zl.ai.gladosclaw.providers.media;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.Data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Portable, credential-free media adapter. A bound model stores a versioned snapshot. */
@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
public class MediaAdapterPack {
    private int schemaVersion = 1;
    private String id;
    private String version = "1.0.0";
    private String name;
    private String description;
    private String kind = "http";
    private String pluginId;
    private String authHeader = "Authorization";
    private String authPrefix = "Bearer ";
    private List<String> allowedHosts = new ArrayList<>();
    private Map<String, Operation> operations = new LinkedHashMap<>();

    @Data
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Operation {
        private String name;
        private String mediaType;
        private List<String> tasks = new ArrayList<>();
        private String protocol;
        private String videoModelKind;
        private Map<String, Parameter> parameters = new LinkedHashMap<>();
        private Map<String, InputLimit> inputs = new LinkedHashMap<>();
        private List<List<String>> exclusiveInputs = new ArrayList<>();
        private List<Step> prepare = new ArrayList<>();
        private Step submit;
        private Poll poll;
        private Step result;
        private Step cancel;
        private String taskIdPath = "$.id";
        private String outputsPath = "$.output";
        private String outputMimeType;
        private String outputEncoding = "auto";
        /** Optional mapping for structured artifacts such as workflow filename/subfolder objects. */
        private String outputUrlTemplate;
        /** Workflow is rendered as structured JSON, never evaluated as code. */
        private JsonNode workflow;
        private Map<String, String> bindings = new LinkedHashMap<>();
        private List<String> requiredNodes = new ArrayList<>();
        private Step probe;
        private long timeoutMs = 600_000;
    }

    @Data
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Parameter {
        private String title;
        private String type = "string";
        private boolean required;
        private JsonNode defaultValue;
        private Double min;
        private Double max;
        private Integer maxLength;
        private List<JsonNode> values = new ArrayList<>();
        private boolean advanced;
    }

    @Data
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class InputLimit {
        private int min;
        private int max = 1;
        private long maxBytes = 10 * 1024 * 1024;
        private List<String> mimeTypes = new ArrayList<>();
    }

    @Data
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Step {
        private String id;
        private String method = "POST";
        /** Relative to the configured provider; absolute URLs still pass the host policy. */
        private String path;
        private Map<String, String> headers = new LinkedHashMap<>();
        private JsonNode body;
        private Map<String, String> form = new LinkedHashMap<>();
        /** multipart field -> template resolving to a data URL. No arbitrary local paths. */
        private Map<String, String> files = new LinkedHashMap<>();
    }

    @Data
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Poll {
        private Step request;
        private String statusPath = "$.status";
        /** Explicit state for an empty history response; absent means malformed response. */
        private String missingStatus;
        private List<String> pending = List.of("pending", "queued", "running", "processing");
        private List<String> success = List.of("succeeded", "completed", "success");
        private List<String> failure = List.of("failed", "error", "canceled", "cancelled");
        private long intervalMs = 2000;
        private int maxAttempts = 300;
    }
}
