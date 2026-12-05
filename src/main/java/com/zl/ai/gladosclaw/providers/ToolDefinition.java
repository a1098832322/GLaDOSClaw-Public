package com.zl.ai.gladosclaw.providers;

import lombok.Getter;
import lombok.Setter;

import java.util.Map;

@Getter
@Setter
/**
 * Tool definition for LLM function calling
 */
public class ToolDefinition {

    private String type;
    private ToolFunctionDefinition function;

    public ToolDefinition() {
        this.type = "function";
    }

    public ToolDefinition(String name, String description, Map<String, Object> parameters) {
        this.type = "function";
        this.function = new ToolFunctionDefinition(name, description, parameters);
    }

    // Getters and Setters

    /**
     * Tool function definition
     */
    public static class ToolFunctionDefinition {
        @Getter
        @Setter
        private String name;
        @Getter
        @Setter
        private String description;
        @Getter
        private Map<String, Object> parameters;

        public ToolFunctionDefinition() {
        }

        public ToolFunctionDefinition(String name, String description, Map<String, Object> parameters) {
            this.name = name;
            this.description = description;
            this.parameters = parameters;
        }

        public void setParameters(Map<String, Object> parameters) {
            this.parameters = parameters;
        }
    }
}
