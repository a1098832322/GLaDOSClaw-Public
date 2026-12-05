package com.zl.ai.gladosclaw.config.imageschema;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 单个生图参数的契约（需求 §4.1 / 附录 A）：声明参数的类型、是否支持、
 * 是否必填、默认值、取值范围与依赖关系。
 *
 * <p>规范名（{@code name}）跨协议稳定（如 {@code negativePrompt}、{@code size}、
 * {@code seed}）；协议适配器负责把规范名映射到各厂商线格式。未在 Schema 中
 * 声明的参数默认不支持——不允许前端显示但后端忽略，也不允许后端静默剥掉
 * 用户选项（设计文档 §4.1 规则）。</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class ImageParameterSchema {

    /** 参数类型：决定 UI 控件与后端校验方式（需求 §5.1 控件映射）。 */
    public enum ParamType {
        /** 开关/复选框；后端严格 boolean。 */
        BOOLEAN("boolean"),
        /** 数字输入/滑杆；后端校验范围、步进与有限值。 */
        INTEGER("integer"),
        /** 同 INTEGER 但允许小数。 */
        NUMBER("number"),
        /** 下拉/单选；后端仅允许声明集合内的值。 */
        ENUM("enum"),
        /** 文本框/多行文本；后端校验长度与格式。 */
        STRING("string"),
        /** 图片上传/受控资源选择；后端校验类型/大小/归属。 */
        IMAGE("image");

        private final String wireValue;

        ParamType(String wireValue) { this.wireValue = wireValue; }

        @JsonValue
        public String wireValue() { return wireValue; }

        @JsonCreator
        public static ParamType fromJson(String value) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException("参数 type 不能为空");
            }
            String normalized = value.trim().toLowerCase(Locale.ROOT);
            for (ParamType type : values()) {
                if (type.wireValue.equals(normalized)) return type;
            }
            throw new IllegalArgumentException("未知参数类型：" + value
                    + "（合法值：boolean/integer/number/enum/string/image）");
        }
    }

    /** 规范参数名（如 prompt / negativePrompt / n / size / seed / steps / mask）。 */
    @JsonProperty("name")
    private String name;

    @JsonProperty("type")
    private ParamType type;

    /**
     * 该模型是否支持本参数。{@code false} 时前端隐藏或说明「不支持」，
     * 后端拒绝携带该参数的请求（不静默丢弃）。
     */
    @JsonProperty("supported")
    private boolean supported = true;

    /** 是否必填（如 prompt）。 */
    @JsonProperty("required")
    private boolean required;

    /** 默认值（JSON 形态；仅 supported=true 时有意义）。 */
    @JsonProperty("default")
    private JsonNode defaultValue;

    /** INTEGER/NUMBER 下界（含）。 */
    @JsonProperty("min")
    private Double min;

    /** INTEGER/NUMBER 上界（含）。 */
    @JsonProperty("max")
    private Double max;

    /** UI 滑杆步进；仅展示用途，后端按有限值校验。 */
    @JsonProperty("step")
    private Double step;

    /** ENUM 合法取值集合。 */
    @JsonProperty("values")
    private List<String> values = new ArrayList<>();

    /** STRING 最大长度。 */
    @JsonProperty("max_length")
    private Integer maxLength;

    /**
     * 条件依赖（需求 §4.1：conditional 参数）。仅支持静态可验证的两种形式：
     * <ul>
     *   <li>{@code capability.maskEdit} —— 依赖能力开关；</li>
     *   <li>{@code task=i2i}（或 t2i）—— 依赖本次任务类型。</li>
     * </ul>
     * 不执行用户脚本；其它形式在 Schema 校验期拒绝。
     */
    @JsonProperty("requires")
    private String requires;

    /** 校验失败时的用户可读原因（需求 §5.2：按字段返回可读错误）。 */
    @JsonProperty("error_message")
    private String errorMessage;

    /** UI 提示（占位文案、说明）；仅展示用途。 */
    @JsonProperty("ui_hint")
    private String uiHint;

    public ImageParameterSchema() {
    }

    public static ImageParameterSchema of(String name, ParamType type) {
        ImageParameterSchema schema = new ImageParameterSchema();
        schema.name = name;
        schema.type = type;
        return schema;
    }

    public ImageParameterSchema unsupported() {
        this.supported = false;
        return this;
    }

    public ImageParameterSchema required() {
        this.required = true;
        return this;
    }

    public ImageParameterSchema range(double min, double max) {
        this.min = min;
        this.max = max;
        return this;
    }

    public ImageParameterSchema values(String... values) {
        this.values = List.of(values);
        return this;
    }

    public ImageParameterSchema requires(String requires) {
        this.requires = requires;
        return this;
    }

    public ImageParameterSchema errorMessage(String message) {
        this.errorMessage = message;
        return this;
    }

    /** 结构校验。返回可直接展示的中文错误；空表示通过。 */
    public Optional<String> validate() {
        if (name == null || name.isBlank()) return Optional.of("参数缺少 name");
        if (type == null) return Optional.of("参数 " + name + " 缺少 type");
        if (min != null && max != null && max < min) {
            return Optional.of("参数 " + name + " 的 max（" + max + "）不能小于 min（" + min + "）");
        }
        if (type == ParamType.ENUM && (values == null || values.isEmpty())) {
            return Optional.of("枚举参数 " + name + " 必须声明 values");
        }
        if (requires != null && !isStaticRequires(requires)) {
            return Optional.of("参数 " + name + " 的 requires 不合法：" + requires
                    + "（仅支持 capability.<flag> 或 task=<t2i|i2i>，不执行脚本）");
        }
        return Optional.empty();
    }

    /** requires 语法白名单：capability.&lt;flag&gt; 或 task=&lt;t2i|i2i&gt;。 */
    @JsonIgnore
    public static boolean isStaticRequires(String requires) {
        if (requires == null) return false;
        String trimmed = requires.trim();
        if (trimmed.startsWith("capability.")) {
            return trimmed.length() > "capability.".length()
                    && trimmed.substring("capability.".length()).matches("[A-Za-z0-9_]+");
        }
        if (trimmed.startsWith("task=")) {
            String task = trimmed.substring("task=".length()).toLowerCase(Locale.ROOT);
            return task.equals("t2i") || task.equals("i2i");
        }
        return false;
    }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public ParamType getType() { return type; }
    public void setType(ParamType type) { this.type = type; }
    public boolean isSupported() { return supported; }
    public void setSupported(boolean supported) { this.supported = supported; }
    public boolean isRequired() { return required; }
    public void setRequired(boolean required) { this.required = required; }
    public JsonNode getDefaultValue() { return defaultValue; }
    public void setDefaultValue(JsonNode defaultValue) { this.defaultValue = defaultValue; }
    public Double getMin() { return min; }
    public void setMin(Double min) { this.min = min; }
    public Double getMax() { return max; }
    public void setMax(Double max) { this.max = max; }
    public Double getStep() { return step; }
    public void setStep(Double step) { this.step = step; }
    public List<String> getValues() { return values; }
    public void setValues(List<String> values) { this.values = values; }
    public Integer getMaxLength() { return maxLength; }
    public void setMaxLength(Integer maxLength) { this.maxLength = maxLength; }
    public String getRequires() { return requires; }
    public void setRequires(String requires) { this.requires = requires; }
    public String getErrorMessage() { return errorMessage; }
    public void setErrorMessage(String errorMessage) { this.errorMessage = errorMessage; }
    public String getUiHint() { return uiHint; }
    public void setUiHint(String uiHint) { this.uiHint = uiHint; }
}
