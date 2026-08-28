package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 模型配置
 * 通过 definitions 定义具体模型与 provider 的映射关系
 */
@Data
public class ModelsConfig {

    /**
     * 模型定义映射表
     * key: 模型名称（如 "qwen3-max", "gpt-4o"）
     * value: 模型定义
     */
    @JsonProperty("definitions")
    private Map<String, ModelDefinition> definitions = new ConcurrentHashMap<>();

    public ModelsConfig() {
        // 模型定义从配置文件加载，不写入硬编码默认值
        this.definitions = new ConcurrentHashMap<>();
    }

    /**
     * 模型定义
     */
    @Data
    public static class ModelDefinition {
        /**
         * 使用的提供商（必须在 providers 中定义）
         */
        @JsonProperty("provider")
        private String provider;

        /**
         * 实际的模型名称
         */
        @JsonProperty("model")
        private String model;

        /**
         * 最大上下文长度（Token）
         */
        @JsonProperty("max_context_size")
        private Integer maxContextSize;

        /**
         * 模型描述（可选）
         */
        @JsonProperty("description")
        private String description;

        /**
         * 是否支持思考/推理过程（如 DeepSeek R1、Qwen3-thinking、OpenAI o1）
         */
        @JsonProperty("supports_thinking")
        private boolean supportsThinking;

        /** 是否支持多模态（识图等） */
        @JsonProperty("supports_vision")
        private boolean supportsVision;

        /** Maximum in-flight requests for this provider/model. Zero means unlimited. */
        @JsonProperty("max_concurrency")
        private int maxConcurrency;

        /** Maximum requests started in a rolling minute. Zero means unlimited. */
        @JsonProperty("rpm_limit")
        private int rpmLimit;


        public ModelDefinition() {
        }

        public ModelDefinition(String provider, String model, Integer maxContextSize) {
            this.provider = provider;
            this.model = model;
            this.maxContextSize = maxContextSize;
        }
    }
}
