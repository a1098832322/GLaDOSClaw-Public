package com.zl.ai.gladosclaw.providers;

import lombok.Getter;
import lombok.Setter;

import java.util.Map;

/**
 * Tool call from the LLM
 */
public class ToolCall {

    @Getter
    @Setter
    private String id;
    @Setter
    @com.fasterxml.jackson.annotation.JsonProperty("callId")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String callId;

    /** Old persisted Chat calls have no separate call_id. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public String getCallId() { return callId == null || callId.isBlank() ? id : callId; }
    @Getter
    @Setter
    private String type;
    @Getter
    @Setter
    private String name;
    @Getter
    private Map<String, Object> arguments;
    @Getter
    private FunctionCall function;

    public ToolCall() {
    }

    public ToolCall(String id, String name, Map<String, Object> arguments) {
        this.id = id;
        this.type = "function";
        this.name = name;
        this.arguments = arguments;
    }

    public void setArguments(Map<String, Object> arguments) {
        this.arguments = arguments;
    }

    public void setFunction(FunctionCall function) {
        this.function = function;
        if (function != null) {
            this.name = function.getName();
        }
    }

    @Getter
    @Setter
    /**
     * Function call details (OpenAI format)
     */
    public static class FunctionCall {
        private String name;
        private String arguments;

        public FunctionCall() {
        }

        public FunctionCall(String name, String arguments) {
            this.name = name;
            this.arguments = arguments;
        }

    }
}
