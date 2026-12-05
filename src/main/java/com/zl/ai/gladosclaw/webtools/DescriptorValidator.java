package com.zl.ai.gladosclaw.webtools;

import com.fasterxml.jackson.databind.JsonNode;
import com.zl.ai.gladosclaw.webtools.IntegrationDescriptor.ArgumentSpec;
import com.zl.ai.gladosclaw.webtools.IntegrationDescriptor.AuthSpec;
import com.zl.ai.gladosclaw.webtools.IntegrationDescriptor.CacheSpec;
import com.zl.ai.gladosclaw.webtools.IntegrationDescriptor.PollSpec;
import com.zl.ai.gladosclaw.webtools.IntegrationDescriptor.RateLimitSpec;
import com.zl.ai.gladosclaw.webtools.IntegrationDescriptor.RequestSpec;
import com.zl.ai.gladosclaw.webtools.IntegrationDescriptor.ResponseSpec;
import com.zl.ai.gladosclaw.webtools.IntegrationDescriptor.RetrySpec;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 集成描述符校验器与默认值归一化。
 *
 * <p>校验目标（需求 §5.2 / §14）：</p>
 * <ul>
 *   <li>字段级错误可定位，例如 {@code request.baseUrl}、{@code arguments[1].type}；</li>
 *   <li>占位符必须引用已声明的参数/密钥，{@code {taskId}} 只允许出现在轮询请求；</li>
 *   <li>SEARCH / FETCH 必须具备可映射的响应结构；</li>
 *   <li>轮询、限流、重试、缓存参数在安全范围内。</li>
 * </ul>
 */
public final class DescriptorValidator {

    private static final Pattern ID_PATTERN = Pattern.compile("[a-z0-9][a-z0-9_-]{1,63}");
    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("\\{([^{}]+)}");
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE");
    private static final Set<String> TYPES = Set.of("string", "integer", "number", "boolean");

    /** 单条字段级错误。 */
    public record ValidationError(String path, String message) {
    }

    /** 校验结果。 */
    public record Result(List<ValidationError> errors) {

        public Result {
            errors = errors == null ? List.of() : List.copyOf(errors);
        }

        public boolean valid() {
            return errors.isEmpty();
        }

        public static Result ok() {
            return new Result(List.of());
        }
    }

    /**
     * 应用缺失字段的默认值（原地修改并返回同一实例）。
     */
    public IntegrationDescriptor normalize(IntegrationDescriptor descriptor) {
        if (descriptor == null) {
            return null;
        }
        if (descriptor.getVersion() <= 0) {
            descriptor.setVersion(1);
        }
        if (descriptor.getArguments() == null) {
            descriptor.setArguments(new ArrayList<>());
        }
        if (descriptor.getSecrets() == null) {
            descriptor.setSecrets(new ArrayList<>());
        }
        normalizeRequest(descriptor.getRequest());

        ResponseSpec response = descriptor.getResponse();
        if (response != null) {
            if (response.getFields() == null) {
                response.setFields(new LinkedHashMap<>());
            }
        }

        PollSpec poll = descriptor.getPoll();
        if (poll != null) {
            if (poll.getStatusMapping() == null) {
                poll.setStatusMapping(new LinkedHashMap<>());
            }
            if (poll.getResultFields() == null) {
                poll.setResultFields(new LinkedHashMap<>());
            }
            if (poll.getIntervalMs() <= 0) {
                poll.setIntervalMs(2000);
            }
            if (poll.getMaxWaitMs() <= 0) {
                poll.setMaxWaitMs(300000);
            }
            if (poll.getMaxAttempts() <= 0) {
                poll.setMaxAttempts(150);
            }
            normalizeRequest(poll.getRequest());
        }

        if (descriptor.getAuth() != null && descriptor.getAuth().getType() == null) {
            descriptor.getAuth().setType(AuthSpec.Type.NONE);
        }
        if (descriptor.getRateLimit() == null) {
            descriptor.setRateLimit(new RateLimitSpec());
        } else {
            if (descriptor.getRateLimit().getQps() <= 0) {
                descriptor.getRateLimit().setQps(4);
            }
            if (descriptor.getRateLimit().getBurst() <= 0) {
                descriptor.getRateLimit().setBurst(8);
            }
        }
        if (descriptor.getRetry() == null) {
            descriptor.setRetry(new RetrySpec());
        } else {
            RetrySpec retry = descriptor.getRetry();
            if (retry.getMaxAttempts() <= 0) {
                retry.setMaxAttempts(3);
            }
            if (retry.getRetryable() == null) {
                retry.setRetryable(new ArrayList<>(List.of(408, 429, 500, 502, 503, 504)));
            }
            if (retry.getNonRetryable() == null) {
                retry.setNonRetryable(new ArrayList<>(List.of(400, 401, 402, 403, 404, 413)));
            }
            if (retry.getBackoffMs() == null) {
                retry.setBackoffMs(new ArrayList<>(List.of(500L, 1500L)));
            }
        }
        if (descriptor.getCache() == null) {
            descriptor.setCache(new CacheSpec());
        } else if (descriptor.getCache().getTtlSeconds() < 0) {
            descriptor.getCache().setTtlSeconds(60);
        }
        return descriptor;
    }

    private void normalizeRequest(RequestSpec request) {
        if (request == null) {
            return;
        }
        if (request.getMethod() == null || request.getMethod().isBlank()) {
            request.setMethod("GET");
        } else {
            request.setMethod(request.getMethod().trim().toUpperCase());
        }
        if (request.getHeaders() == null) {
            request.setHeaders(new LinkedHashMap<>());
        }
        if (request.getQuery() == null) {
            request.setQuery(new LinkedHashMap<>());
        }
        if (request.getTimeoutMs() <= 0) {
            request.setTimeoutMs(15000);
        }
    }

    /**
     * 校验描述符；不修改入参。
     */
    public Result validate(IntegrationDescriptor descriptor) {
        List<ValidationError> errors = new ArrayList<>();
        if (descriptor == null) {
            errors.add(new ValidationError("descriptor", "描述符不能为空"));
            return new Result(errors);
        }

        if (descriptor.getId() == null || !ID_PATTERN.matcher(descriptor.getId()).matches()) {
            errors.add(new ValidationError("id", "id 必须匹配 [a-z0-9][a-z0-9_-]{1,63}"));
        }
        if (isBlank(descriptor.getDisplayName())) {
            errors.add(new ValidationError("displayName", "displayName 不能为空"));
        }
        if (descriptor.getCategory() == null) {
            errors.add(new ValidationError("category", "category 不能为空"));
        }

        Set<String> argumentNames = new HashSet<>();
        Set<String> secretNames = new HashSet<>();
        validateArguments(descriptor.getArguments(), argumentNames, errors);
        validateSecrets(descriptor.getSecrets(), secretNames, errors);

        if (descriptor.getRequest() == null) {
            errors.add(new ValidationError("request", "请求配置不能为空"));
        } else {
            validateRequest(descriptor.getRequest(), "request", argumentNames, secretNames,
                    false, false, errors);
        }

        validateResponse(descriptor, errors);
        validateAuth(descriptor.getAuth(), secretNames, errors);
        validatePoll(descriptor.getPoll(), argumentNames, secretNames, errors);
        validateLimits(descriptor, errors);
        return new Result(errors);
    }

    // ------------------------------------------------------------------
    // 参数 / 密钥
    // ------------------------------------------------------------------

    private void validateArguments(List<ArgumentSpec> arguments, Set<String> names,
                                   List<ValidationError> errors) {
        if (arguments == null) {
            return;
        }
        for (int i = 0; i < arguments.size(); i++) {
            ArgumentSpec spec = arguments.get(i);
            String path = "arguments[" + i + "]";
            if (spec == null) {
                errors.add(new ValidationError(path, "参数声明不能为空"));
                continue;
            }
            if (isBlank(spec.getName())) {
                errors.add(new ValidationError(path + ".name", "参数名不能为空"));
            } else if (!names.add(spec.getName())) {
                errors.add(new ValidationError(path + ".name", "参数名重复：" + spec.getName()));
            }
            if (spec.getType() == null || !TYPES.contains(spec.getType())) {
                errors.add(new ValidationError(path + ".type",
                        "参数类型必须为 string/integer/number/boolean"));
            } else if (!matchesType(spec.getType(), spec.getDefaultValue())) {
                errors.add(new ValidationError(path + ".defaultValue",
                        "默认值与参数类型 " + spec.getType() + " 不匹配"));
            }
            if (spec.getMinimum() != null && spec.getMaximum() != null
                    && spec.getMinimum() > spec.getMaximum()) {
                errors.add(new ValidationError(path + ".minimum", "minimum 不能大于 maximum"));
            }
            if (spec.getEnumValues() != null) {
                for (int j = 0; j < spec.getEnumValues().size(); j++) {
                    if (isBlank(spec.getEnumValues().get(j))) {
                        errors.add(new ValidationError(path + ".enum[" + j + "]",
                                "枚举值不能为空"));
                    }
                }
            }
        }
    }

    private void validateSecrets(List<String> secrets, Set<String> names,
                                 List<ValidationError> errors) {
        if (secrets == null) {
            return;
        }
        for (int i = 0; i < secrets.size(); i++) {
            String secret = secrets.get(i);
            if (isBlank(secret)) {
                errors.add(new ValidationError("secrets[" + i + "]", "密钥名称不能为空"));
            } else if (!names.add(secret)) {
                errors.add(new ValidationError("secrets[" + i + "]", "密钥名称重复：" + secret));
            }
        }
    }

    // ------------------------------------------------------------------
    // 请求 / 响应 / 鉴权 / 轮询 / 限额
    // ------------------------------------------------------------------

    private void validateRequest(RequestSpec request, String prefix,
                                 Set<String> argumentNames, Set<String> secretNames,
                                 boolean allowTaskId, boolean pollRequest,
                                 List<ValidationError> errors) {
        String method = request.getMethod() == null ? "GET" : request.getMethod().trim().toUpperCase();
        if (!METHODS.contains(method)) {
            errors.add(new ValidationError(prefix + ".method",
                    "method 必须为 GET/POST/PUT/PATCH/DELETE"));
        }
        validateBaseUrl(request.getBaseUrl(), prefix + ".baseUrl", errors);

        long timeout = request.getTimeoutMs();
        if (timeout < 1000 || timeout > 120000) {
            errors.add(new ValidationError(prefix + ".timeoutMs", "timeoutMs 必须在 1000~120000 之间"));
        }

        scanRequestPlaceholders(request, prefix, argumentNames, secretNames,
                allowTaskId, pollRequest, errors);
    }

    private void validateBaseUrl(String baseUrl, String path, List<ValidationError> errors) {
        if (isBlank(baseUrl)) {
            errors.add(new ValidationError(path, "baseUrl 不能为空"));
            return;
        }
        try {
            URI uri = new URI(baseUrl.trim());
            if (!uri.isAbsolute() || uri.getScheme() == null) {
                errors.add(new ValidationError(path, "baseUrl 必须是绝对 URL"));
                return;
            }
            String scheme = uri.getScheme().toLowerCase();
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                errors.add(new ValidationError(path, "baseUrl 仅支持 http/https"));
            }
            if (uri.getUserInfo() != null) {
                errors.add(new ValidationError(path, "baseUrl 不允许包含用户名或密码"));
            }
            if (isBlank(uri.getHost())) {
                errors.add(new ValidationError(path, "baseUrl 必须包含主机名"));
            }
        } catch (Exception e) {
            errors.add(new ValidationError(path, "baseUrl 不是合法的 URL：" + e.getMessage()));
        }
    }

    private void validateResponse(IntegrationDescriptor descriptor, List<ValidationError> errors) {
        IntegrationCategory category = descriptor.getCategory();
        ResponseSpec response = descriptor.getResponse();
        if (category == IntegrationCategory.SEARCH) {
            if (response == null || isBlank(response.getResultsPath())) {
                errors.add(new ValidationError("response.resultsPath",
                        "SEARCH 描述符必须声明 response.resultsPath"));
            }
            if (response == null || response.getFields() == null) {
                errors.add(new ValidationError("response.fields",
                        "SEARCH 描述符必须声明 response.fields（至少包含 title 与 url）"));
            } else {
                if (isBlank(response.getFields().get("title"))) {
                    errors.add(new ValidationError("response.fields.title",
                            "SEARCH 描述符必须映射 title 字段"));
                }
                if (isBlank(response.getFields().get("url"))) {
                    errors.add(new ValidationError("response.fields.url",
                            "SEARCH 描述符必须映射 url 字段"));
                }
            }
        } else if (category == IntegrationCategory.FETCH) {
            if (response == null || response.getFields() == null || response.getFields().isEmpty()) {
                errors.add(new ValidationError("response.fields",
                        "FETCH 描述符必须声明 response.fields"));
            } else {
                boolean hasText = hasNonBlankField(response.getFields(), "text")
                        || hasNonBlankField(response.getFields(), "content")
                        || hasNonBlankField(response.getFields(), "body");
                if (!hasText) {
                    errors.add(new ValidationError("response.fields.text",
                            "FETCH 描述符必须映射 text/content/body 之一"));
                }
            }
        }
    }

    private boolean hasNonBlankField(Map<String, String> fields, String key) {
        return fields != null && !isBlank(fields.get(key));
    }

    private void validateAuth(AuthSpec auth, Set<String> secretNames,
                              List<ValidationError> errors) {
        if (auth == null || auth.getType() == null || auth.getType() == AuthSpec.Type.NONE) {
            return;
        }
        if (isBlank(auth.getSecretKey())) {
            errors.add(new ValidationError("auth.secretKey", "鉴权方式需要声明 auth.secretKey"));
        } else if (!secretNames.contains(auth.getSecretKey())) {
            errors.add(new ValidationError("auth.secretKey",
                    "auth.secretKey 必须在 secrets 中声明：" + auth.getSecretKey()));
        }
    }

    private void validatePoll(PollSpec poll, Set<String> argumentNames, Set<String> secretNames,
                              List<ValidationError> errors) {
        if (poll == null) {
            return;
        }
        if (isBlank(poll.getTaskIdPath())) {
            errors.add(new ValidationError("poll.taskIdPath", "轮询配置必须声明 taskIdPath"));
        }
        if (poll.getRequest() == null) {
            errors.add(new ValidationError("poll.request", "轮询配置必须声明 request"));
        } else {
            validateRequest(poll.getRequest(), "poll.request", argumentNames, secretNames,
                    true, true, errors);
        }
        if (isBlank(poll.getStatusPath())) {
            errors.add(new ValidationError("poll.statusPath", "轮询配置必须声明 statusPath"));
        }
        Map<String, String> mapping = poll.getStatusMapping();
        if (mapping == null || mapping.isEmpty()) {
            errors.add(new ValidationError("poll.statusMapping", "statusMapping 不能为空"));
        } else {
            boolean hasSuccess = false;
            boolean hasFailure = false;
            for (String value : mapping.values()) {
                if ("SUCCESS".equalsIgnoreCase(trim(value))) {
                    hasSuccess = true;
                } else if ("FAILURE".equalsIgnoreCase(trim(value))) {
                    hasFailure = true;
                }
            }
            if (!hasSuccess) {
                errors.add(new ValidationError("poll.statusMapping",
                        "statusMapping 必须包含映射到 SUCCESS 的状态"));
            }
            if (!hasFailure) {
                errors.add(new ValidationError("poll.statusMapping",
                        "statusMapping 必须包含映射到 FAILURE 的状态"));
            }
        }
        if (poll.getIntervalMs() < 100 || poll.getIntervalMs() > 60000) {
            errors.add(new ValidationError("poll.intervalMs", "intervalMs 必须在 100~60000 之间"));
        }
        if (poll.getMaxWaitMs() < 1000 || poll.getMaxWaitMs() > 1800000) {
            errors.add(new ValidationError("poll.maxWaitMs", "maxWaitMs 必须在 1000~1800000 之间"));
        }
        if (poll.getMaxAttempts() < 1 || poll.getMaxAttempts() > 1000) {
            errors.add(new ValidationError("poll.maxAttempts", "maxAttempts 必须在 1~1000 之间"));
        }
    }

    private void validateLimits(IntegrationDescriptor descriptor, List<ValidationError> errors) {
        RateLimitSpec rateLimit = descriptor.getRateLimit();
        if (rateLimit != null && (rateLimit.getQps() < 1 || rateLimit.getQps() > 100)) {
            errors.add(new ValidationError("rateLimit.qps", "qps 必须在 1~100 之间"));
        }
        if (rateLimit != null && (rateLimit.getBurst() < 1 || rateLimit.getBurst() > 1000)) {
            errors.add(new ValidationError("rateLimit.burst", "burst 必须在 1~1000 之间"));
        }
        RetrySpec retry = descriptor.getRetry();
        if (retry != null && (retry.getMaxAttempts() < 1 || retry.getMaxAttempts() > 10)) {
            errors.add(new ValidationError("retry.maxAttempts", "maxAttempts 必须在 1~10 之间"));
        }
        CacheSpec cache = descriptor.getCache();
        if (cache != null && (cache.getTtlSeconds() < 0 || cache.getTtlSeconds() > 3600)) {
            errors.add(new ValidationError("cache.ttlSeconds", "ttlSeconds 必须在 0~3600 之间"));
        }
    }

    // ------------------------------------------------------------------
    // 占位符
    // ------------------------------------------------------------------

    private void scanRequestPlaceholders(RequestSpec request, String prefix,
                                         Set<String> argumentNames, Set<String> secretNames,
                                         boolean allowTaskId, boolean pollRequest,
                                         List<ValidationError> errors) {
        checkPlaceholders(request.getPath(), prefix + ".path", argumentNames, secretNames,
                allowTaskId, pollRequest, errors);
        if (request.getHeaders() != null) {
            for (Map.Entry<String, String> entry : request.getHeaders().entrySet()) {
                checkPlaceholders(entry.getValue(), prefix + ".headers[" + entry.getKey() + "]",
                        argumentNames, secretNames, allowTaskId, pollRequest, errors);
            }
        }
        if (request.getQuery() != null) {
            scanValue(request.getQuery(), prefix + ".query", argumentNames, secretNames,
                    allowTaskId, pollRequest, errors);
        }
        if (request.getBody() != null) {
            scanValue(request.getBody(), prefix + ".body", argumentNames, secretNames,
                    allowTaskId, pollRequest, errors);
        }
    }

    private void scanValue(Object value, String path, Set<String> argumentNames,
                           Set<String> secretNames, boolean allowTaskId, boolean pollRequest,
                           List<ValidationError> errors) {
        if (value == null) {
            return;
        }
        if (value instanceof JsonNode node) {
            scanNode(node, path, argumentNames, secretNames, allowTaskId, pollRequest, errors);
        } else if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                scanValue(entry.getValue(), path + "." + entry.getKey(), argumentNames,
                        secretNames, allowTaskId, pollRequest, errors);
            }
        } else if (value instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                scanValue(list.get(i), path + "[" + i + "]", argumentNames, secretNames,
                        allowTaskId, pollRequest, errors);
            }
        } else if (value instanceof String text) {
            checkPlaceholders(text, path, argumentNames, secretNames, allowTaskId,
                    pollRequest, errors);
        }
    }

    private void scanNode(JsonNode node, String path, Set<String> argumentNames,
                          Set<String> secretNames, boolean allowTaskId, boolean pollRequest,
                          List<ValidationError> errors) {
        if (node == null) {
            return;
        }
        if (node.isTextual()) {
            checkPlaceholders(node.asText(), path, argumentNames, secretNames, allowTaskId,
                    pollRequest, errors);
        } else if (node.isObject()) {
            node.fields().forEachRemaining(entry ->
                    scanNode(entry.getValue(), path + "." + entry.getKey(), argumentNames,
                            secretNames, allowTaskId, pollRequest, errors));
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                scanNode(node.get(i), path + "[" + i + "]", argumentNames, secretNames,
                        allowTaskId, pollRequest, errors);
            }
        }
    }

    private void checkPlaceholders(String text, String path, Set<String> argumentNames,
                                   Set<String> secretNames, boolean allowTaskId,
                                   boolean pollRequest, List<ValidationError> errors) {
        if (text == null || text.isEmpty()) {
            return;
        }
        Matcher matcher = PLACEHOLDER_PATTERN.matcher(text);
        while (matcher.find()) {
            String token = matcher.group(1).trim();
            if (token.startsWith("arg.")) {
                String name = token.substring(4).trim();
                if (pollRequest) {
                    errors.add(new ValidationError(path,
                            "轮询请求不支持参数占位符 {" + token + "}"));
                } else if (name.isEmpty() || !argumentNames.contains(name)) {
                    errors.add(new ValidationError(path,
                            "占位符 {" + token + "} 引用了未声明的参数 " + name));
                }
            } else if (token.startsWith("secret.")) {
                String name = token.substring(7).trim();
                if (name.isEmpty() || !secretNames.contains(name)) {
                    errors.add(new ValidationError(path,
                            "占位符 {" + token + "} 引用了未声明的密钥 " + name));
                }
            } else if ("taskId".equals(token)) {
                if (!allowTaskId) {
                    errors.add(new ValidationError(path,
                            "占位符 {taskId} 仅允许出现在轮询请求中"));
                }
            } else {
                errors.add(new ValidationError(path,
                        "未知占位符 {" + token + "}，只支持 {arg.x}、{secret.x}"
                                + (allowTaskId ? "、{taskId}" : "")));
            }
        }
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private static boolean matchesType(String type, Object value) {
        if (value == null) {
            return true;
        }
        return switch (type) {
            case "string" -> value instanceof String;
            case "integer" -> value instanceof Integer || value instanceof Long
                    || value instanceof Short || value instanceof Byte
                    || (value instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue()))
                    || (value instanceof String s && isIntegerString(s));
            case "number" -> value instanceof Number
                    || (value instanceof String s && isNumberString(s));
            case "boolean" -> value instanceof Boolean
                    || (value instanceof String s && ("true".equalsIgnoreCase(s)
                    || "false".equalsIgnoreCase(s)));
            default -> false;
        };
    }

    private static boolean isIntegerString(String value) {
        try {
            Long.parseLong(value.trim());
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static boolean isNumberString(String value) {
        try {
            Double.parseDouble(value.trim());
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }
}
