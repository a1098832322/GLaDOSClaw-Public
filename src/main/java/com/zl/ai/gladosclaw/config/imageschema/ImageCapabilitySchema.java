package com.zl.ai.gladosclaw.config.imageschema;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 模型能力契约（需求 §4.1）：声明「这个模型/版本能做什么」，与协议适配器
 * （「如何与 API 说话」）和执行配置（「如何获得结果」）正交，不得互相推导。
 *
 * <p>能力描述的是具体模型/版本的事实，不是供应商泛化能力；未经验证的能力
 * 必须标注证据等级，由 {@link EvidenceLevel} 表达（设计文档 §12.1）。</p>
 *
 * <p>序列化进 {@code config.json} 的 {@code image_parameter_schema} 子树；
 * 全部字段可省略，缺省语义见各字段注释。</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class ImageCapabilitySchema {

    /** schema 版本：结构演进时递增，旧版本数据按兼容规则读取。 */
    @JsonProperty("schema_version")
    private int schemaVersion = ImageModelSchema.CURRENT_SCHEMA_VERSION;

    /** 支持的任务类型（t2i / i2i）。空列表 = 未声明，按派生默认处理。 */
    @JsonProperty("tasks")
    private List<String> tasks = new ArrayList<>();

    /** 是否支持遮罩编辑（mask 仅在 i2i 且本项为 true 时可用）。 */
    @JsonProperty("mask_edit")
    private Boolean maskEdit;

    /** 单次生成数量范围；null = 未声明（派生默认 1~4）。 */
    @JsonProperty("batch_count")
    private Range batchCount;

    /** 输入参考图约束；null = 未声明（按协议派生）。 */
    @JsonProperty("reference_images")
    private ReferenceImages referenceImages;

    /** 输出格式（png/jpeg/webp）。空 = 未声明。 */
    @JsonProperty("output_formats")
    private List<String> outputFormats = new ArrayList<>();

    /** 能力证据等级：未验证的能力默认关闭并显式显示「未确认」。 */
    @JsonProperty("evidence")
    private EvidenceLevel evidence = EvidenceLevel.DERIVED;

    /** 能力来源说明（如「内置模板」「管理员声明」「厂商文档」）。 */
    @JsonProperty("source")
    private String source;

    /** 能力确认时间（ISO-8601）；仅记录，不做过期裁剪。 */
    @JsonProperty("updated_at")
    private String updatedAt;

    public ImageCapabilitySchema() {
    }

    /** 支持任务判断：未声明 tasks 时按协议派生默认（都支持，由协议层兜底）。 */
    public boolean supportsTask(String task) {
        if (tasks == null || tasks.isEmpty()) return true;
        return tasks.stream().anyMatch(t -> t != null && t.equalsIgnoreCase(task));
    }

    public boolean isMaskEdit() {
        return Boolean.TRUE.equals(maskEdit);
    }

    /** 数量上限：未声明时返回派生默认。 */
    public int maxBatchCount() {
        return batchCount == null ? ImageModelSchema.DERIVED_DEFAULT_MAX_COUNT : batchCount.max;
    }

    public int minBatchCount() {
        return batchCount == null ? 1 : batchCount.min;
    }

    /** 参考图上限：未声明时返回派生默认。 */
    public int maxReferenceImages() {
        return referenceImages == null ? 0 : referenceImages.max;
    }

    /**
     * 结构校验（需求 §4.1：Schema 必须可静态验证）。返回可直接展示的中文错误；
     * 空表示通过。min&gt;max、任务名非法等在这里拦截，不等到请求期。
     */
    public Optional<String> validate() {
        if (batchCount != null) {
            Optional<String> rangeError = batchCount.validate("batch_count");
            if (rangeError.isPresent()) return rangeError;
        }
        if (referenceImages != null) {
            Optional<String> rangeError = referenceImages.validate("reference_images");
            if (rangeError.isPresent()) return rangeError;
        }
        if (tasks != null) {
            for (String task : tasks) {
                if (task == null || task.isBlank()) {
                    return Optional.of("capabilities.tasks 不能包含空项");
                }
                String normalized = task.trim().toLowerCase(Locale.ROOT);
                if (!normalized.equals("t2i") && !normalized.equals("i2i")) {
                    return Optional.of("capabilities.tasks 只能包含 t2i 或 i2i，当前：" + task);
                }
            }
        }
        if (evidence == null) {
            return Optional.of("capabilities.evidence 不能为空（未知能力必须标注证据等级）");
        }
        return Optional.empty();
    }

    /** 数值范围（含边界）。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static final class Range {

        @JsonProperty("min")
        private int min = 1;

        @JsonProperty("max")
        private int max = ImageModelSchema.DERIVED_DEFAULT_MAX_COUNT;

        public Range() {
        }

        public Range(int min, int max) {
            this.min = min;
            this.max = max;
        }

        public Optional<String> validate(String field) {
            if (min < 0) return Optional.of(field + ".min 不能为负数");
            if (max < min) return Optional.of(field + ".max（" + max + "）不能小于 min（" + min + "）");
            return Optional.empty();
        }

        public int getMin() { return min; }
        public void setMin(int min) { this.min = min; }
        public int getMax() { return max; }
        public void setMax(int max) { this.max = max; }

        @JsonIgnore
        public boolean isEmpty() { return min == 0 && max == 0; }
    }

    /** 参考图输入约束。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static final class ReferenceImages {

        @JsonProperty("min")
        private int min = 0;

        @JsonProperty("max")
        private int max = 0;

        /** 支持的图片 MIME（image/png、image/jpeg…）。空 = 未声明。 */
        @JsonProperty("formats")
        private List<String> formats = new ArrayList<>();

        public ReferenceImages() {
        }

        public ReferenceImages(int min, int max) {
            this.min = min;
            this.max = max;
        }

        public Optional<String> validate(String field) {
            if (min < 0 || max < 0) return Optional.of(field + " 的 min/max 不能为负数");
            if (max < min) return Optional.of(field + ".max（" + max + "）不能小于 min（" + min + "）");
            return Optional.empty();
        }

        public int getMin() { return min; }
        public void setMin(int min) { this.min = min; }
        public int getMax() { return max; }
        public void setMax(int max) { this.max = max; }
        public List<String> getFormats() { return formats; }
        public void setFormats(List<String> formats) { this.formats = formats; }
    }

    public int getSchemaVersion() { return schemaVersion; }
    public void setSchemaVersion(int schemaVersion) { this.schemaVersion = schemaVersion; }
    public List<String> getTasks() { return tasks; }
    public void setTasks(List<String> tasks) { this.tasks = tasks; }
    public Boolean getMaskEdit() { return maskEdit; }
    public void setMaskEdit(Boolean maskEdit) { this.maskEdit = maskEdit; }
    public Range getBatchCount() { return batchCount; }
    public void setBatchCount(Range batchCount) { this.batchCount = batchCount; }
    public ReferenceImages getReferenceImages() { return referenceImages; }
    public void setReferenceImages(ReferenceImages referenceImages) { this.referenceImages = referenceImages; }
    public List<String> getOutputFormats() { return outputFormats; }
    public void setOutputFormats(List<String> outputFormats) { this.outputFormats = outputFormats; }
    public EvidenceLevel getEvidence() { return evidence; }
    public void setEvidence(EvidenceLevel evidence) { this.evidence = evidence; }
    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }
    public String getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(String updatedAt) { this.updatedAt = updatedAt; }
}
