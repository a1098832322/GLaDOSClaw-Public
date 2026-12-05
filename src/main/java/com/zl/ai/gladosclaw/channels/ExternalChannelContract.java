package com.zl.ai.gladosclaw.channels;

import com.zl.ai.gladosclaw.net.ProxySupport;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Protected, HTTP-backed contract runner used only by the external-channel CI profile. */
public final class ExternalChannelContract {
    public enum Status { NOT_REQUESTED, BLOCKED, FAILED, PASSED }

    public record Result(Status status, String requestId, String failureCode, String diagnostic) {}

    private ExternalChannelContract() {}
    private static final ObjectMapper JSON = new ObjectMapper();

    public static Result run(String token, String target, String sendUrl,
                             String receiveUrl, String cleanupUrl) {
        if (token == null || token.isBlank() || target == null || target.isBlank()
                || sendUrl == null || sendUrl.isBlank() || receiveUrl == null || receiveUrl.isBlank()
                || cleanupUrl == null || cleanupUrl.isBlank()) {
            return new Result(Status.BLOCKED, "", "MISSING_PROTECTED_TARGET", "protected adapter endpoints are required");
        }
        String requestId = "external-contract-" + UUID.randomUUID();
        String body = "{\"requestId\":\"" + json(requestId) + "\",\"target\":\""
                + json(target) + "\",\"text\":\"GLaDOS external contract " + json(requestId) + "\"}";
        HttpClient client = ProxySupport.apply(HttpClient.newBuilder())
                .connectTimeout(Duration.ofSeconds(10)).build();
        boolean sendAttempted = false;
        Result result;
        try {
            HttpResponse<String> send = call(client, sendUrl, token, "POST", body);
            sendAttempted = true;
            if (send.statusCode() == 401 || send.statusCode() == 403) result = failed(requestId, "AUTHENTICATION_REJECTED");
            else if (send.statusCode() == 404) result = failed(requestId, "TARGET_NOT_FOUND");
            else if (send.statusCode() == 429) result = failed(requestId, "RATE_LIMITED");
            else if (send.statusCode() < 200 || send.statusCode() >= 300) result = failed(requestId, "SEND_FAILED");
            else {
                HttpResponse<String> receive = call(client, receiveUrl + (receiveUrl.contains("?") ? "&" : "?")
                        + "requestId=" + java.net.URLEncoder.encode(requestId, java.nio.charset.StandardCharsets.UTF_8),
                        token, "GET", "");
                result = receive.statusCode() >= 200 && receive.statusCode() < 300
                        && receiptMatches(receive.body(), requestId, target)
                        ? new Result(Status.PASSED, requestId, "", "send and structured receipt confirmed")
                        : failed(requestId, "RECEIPT_NOT_CONFIRMED");
            }
        } catch (java.net.http.HttpTimeoutException e) {
            sendAttempted = true;
            result = failed(requestId, "TIMEOUT");
        } catch (Exception e) {
            sendAttempted = true;
            result = failed(requestId, "NETWORK_FAILURE");
        }
        if (!sendAttempted) return result;
        try {
            HttpResponse<String> cleanup = call(client, cleanupUrl, token, "POST",
                    "{\"requestId\":\"" + json(requestId) + "\",\"target\":\"" + json(target) + "\"}");
            if (cleanup.statusCode() < 200 || cleanup.statusCode() >= 300) {
                return failed(requestId, "CLEANUP_FAILED");
            }
            return result.status() == Status.PASSED
                    ? new Result(Status.PASSED, requestId, "", result.diagnostic() + "; cleanup confirmed")
                    : new Result(result.status(), requestId, result.failureCode(),
                    result.diagnostic() + "; cleanup confirmed after failure");
        } catch (Exception cleanupFailure) {
            return failed(requestId, "CLEANUP_FAILED");
        }
    }

    private static boolean receiptMatches(String body, String requestId, String target) {
        try {
            JsonNode root = JSON.readTree(body == null ? "" : body);
            return containsField(root, "requestId", requestId)
                    && (!root.has("target") || target.equals(root.path("target").asText()));
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean containsField(JsonNode node, String field, String expected) {
        if (node == null) return false;
        if (node.isObject()) {
            if (expected.equals(node.path(field).asText(null))) return true;
            var fields = node.fields();
            while (fields.hasNext()) if (containsField(fields.next().getValue(), field, expected)) return true;
        } else if (node.isArray()) {
            for (JsonNode child : node) if (containsField(child, field, expected)) return true;
        }
        return false;
    }

    private static HttpResponse<String> call(HttpClient client, String url, String token,
                                             String method, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(20)).header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json");
        HttpRequest request = "GET".equals(method)
                ? builder.GET().build() : builder.method(method, HttpRequest.BodyPublishers.ofString(body)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static Result failed(String requestId, String code) {
        return new Result(Status.FAILED, requestId, code, "external channel contract failed: " + code);
    }

    private static String json(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\r", " ").replace("\n", " ");
    }
}
