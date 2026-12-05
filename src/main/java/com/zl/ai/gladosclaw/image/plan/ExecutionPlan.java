package com.zl.ai.gladosclaw.image.plan;

import com.zl.ai.gladosclaw.providers.CostQuote;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 不可变执行计划（需求 §4.1）：一次生图<b>将要做什么</b>的完整快照。
 *
 * <p>存在意义是让「用户授权的那件事」可被精确指认：{@link #planHash()} 只由
 * 「将被执行的内容」决定（模型、协议、参数、输入、费用报价），不含 taskId 这类
 * 每次调用都不同的标识。因此：</p>
 * <ul>
 *   <li>配置或参数一变 → hash 变 → 旧授权自动失效，必须重新确认；</li>
 *   <li>重试任务时用新 hash 比对，杜绝「拿旧授权跑新参数」。</li>
 * </ul>
 *
 * <p>隐私约束：{@link #inputImageRefs()} 只放<b>不可逆的描述符</b>
 * （序号 / MIME / 字节数），绝不含 base64 或被引用文件的绝对路径；{@code parameters}
 * 不含 API Key。</p>
 *
 * @param taskId          本计划的所属任务（不参与 hash）
 * @param modelName       模型登记名（用户/自动选型命中的那个）
 * @param actualModelId   发往上游的真实模型 ID（如 {@code qwen-image-3.0}）
 * @param providerId      提供商配置名
 * @param protocol        协议 wire 值（如 {@code openai_images}）
 * @param taskMode        T2I / I2I
 * @param async           是否走异步任务协议
 * @param parameters      参与执行的参数快照（只读）
 * @param inputImageRefs  参考图/遮罩的不可逆描述符
 * @param costQuote       费用三态报价（未知 ≠ 0）
 * @param authorizationId 授权凭据 ID（不参与 hash；未授权时为 null）
 * @param createdAt       计划创建时刻（不参与 hash）
 */
public record ExecutionPlan(String taskId, String modelName, String actualModelId, String providerId,
                            String protocol, String taskMode, boolean async,
                            Map<String, Object> parameters, List<String> inputImageRefs,
                            CostQuote costQuote, String authorizationId, long createdAt) {

    /** 规范化序列化器：Map 键按字典序输出，保证同一份计划永远得到同一个 hash。 */
    private static final ObjectMapper CANONICAL = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    public ExecutionPlan {
        parameters = parameters == null ? Map.of() : Map.copyOf(parameters);
        inputImageRefs = inputImageRefs == null ? List.of() : List.copyOf(inputImageRefs);
        if (costQuote == null) costQuote = CostQuote.unknown("未计算");
    }

    /** 同计划但挂上授权凭据（hash 不变）。 */
    public ExecutionPlan withAuthorization(String authorizationId) {
        return new ExecutionPlan(taskId, modelName, actualModelId, providerId, protocol, taskMode,
                async, parameters, inputImageRefs, costQuote, authorizationId, createdAt);
    }

    /** 规范 JSON：只含参与 hash 的字段，键序固定。 */
    public String canonicalJson() {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("model", modelName);
        canonical.put("actualModelId", actualModelId);
        canonical.put("provider", providerId);
        canonical.put("protocol", protocol);
        canonical.put("taskMode", taskMode);
        canonical.put("async", async);
        canonical.put("parameters", parameters);
        canonical.put("inputImageRefs", inputImageRefs);
        canonical.put("costKind", costQuote.kind().name());
        canonical.put("costAmount", costQuote.amount());
        canonical.put("costCurrency", costQuote.currency());
        try {
            return CANONICAL.writeValueAsString(canonical);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("执行计划无法规范化序列化", e);
        }
    }

    /** 计划指纹：sha256(规范 JSON)，十六进制。 */
    public String planHash() {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonicalJson().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** 面向确认弹窗/审计的一行人话描述（不含图片字节与凭据）。 */
    public String describe() {
        return modelName + "（" + protocol + "，" + taskMode + (async ? "，异步" : "，同步") + "）"
                + "，共 " + parameters.getOrDefault("n", 1) + " 张，"
                + costQuote.display() + "，计划 " + planHash().substring(0, 12);
    }
}
