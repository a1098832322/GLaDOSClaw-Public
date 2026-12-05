package com.zl.ai.gladosclaw.agent;

import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.providers.*;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class ResponsesToolLoopTest {
    @TempDir Path workspace;
    private final ObjectMapper mapper = new ObjectMapper();
    @Test void localToolRunsOnceAndResultIsPairedAcrossBothResponseModes() throws Exception {
        for (boolean stream : List.of(false, true)) {
            AtomicInteger invocations = new AtomicInteger();
            List<JsonNode> requests = new ArrayList<>();
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v1/responses", exchange -> {
                requests.add(mapper.readTree(exchange.getRequestBody()));
                String output = requests.size() == 1
                        ? "{\"type\":\"function_call\",\"id\":\"fc_1\",\"call_id\":\"call_1\",\"name\":\"read_fixture\",\"arguments\":\"{}\"}"
                        : "{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"finished\"}]}";
                String response = "{\"id\":\"resp_" + requests.size() + "\",\"status\":\"completed\",\"output\":[" + output + "]}";
                if (stream) response = "data: {\"type\":\"response.completed\",\"response\":" + response + "}\n\n";
                byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
            });
            server.start();
            var route = new ModelsConfig.ModelDefinition("fixture", "m", 8192);
            route.setChatProtocol(LLMProtocol.RESPONSES);
            try (HTTPProvider provider = new HTTPProvider("k", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                    "fixture", 5, StreamRecoveryConfig.disabled(), route)) {
                ToolRegistry tools = new ToolRegistry();
                tools.register(new Tool() {
                    public String name() { return "read_fixture"; }
                    public String description() { return "Read fixture"; }
                    public Map<String, Object> parameters() { return Map.of("type", "object", "properties", Map.of()); }
                    public String execute(Map<String, Object> args) { invocations.incrementAndGet(); return "fixture result"; }
                });
                SessionManager sessions = new SessionManager(workspace.resolve("sessions-" + stream).toString());
                ReActExecutor executor = new ReActExecutor(provider, tools, sessions, "m", "fixture", 3, 1024);
                List<Message> history = new ArrayList<>(List.of(Message.user("read")));
                String result = stream ? executor.executeStream(history, "session-" + stream, value -> { })
                        : executor.execute(history, "session-" + stream);
                assertEquals("finished", result); assertEquals(1, invocations.get()); assertEquals(2, requests.size());
                JsonNode input = requests.get(1).path("input");
                JsonNode output = null;
                for (JsonNode item : input) if ("function_call_output".equals(item.path("type").asText())) output = item;
                assertNotNull(output); assertEquals("call_1", output.path("call_id").asText());
                assertTrue(output.path("output").asText().contains("fixture result"));
                assertEquals(requests.get(0).path("prompt_cache_key"), requests.get(1).path("prompt_cache_key"));
                assertEquals("session-" + stream, requests.get(0).path("prompt_cache_key").asText());
                assertEquals("call_1", sessions.getHistory("session-" + stream).stream()
                        .filter(m -> m.getToolCalls() != null && !m.getToolCalls().isEmpty()).findFirst().orElseThrow()
                        .getToolCalls().get(0).getCallId());
            } finally { server.stop(0); }
        }
    }
}
