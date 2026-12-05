package com.zl.ai.gladosclaw.evolution;

import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SoulEvolverTest {

    @TempDir
    Path tempDir;

    @Test
    void truncatedJsonKeepsOnlyCompleteEvolutionEntries() throws Exception {
        String response = """
                {
                  "strengths": [
                    "代码追踪链路清晰",
                    "主动验证继承关系"
                  ],
                  "weaknesses": ["需要减少无依据推断"],
                  "improvements": [
                    {"category": "能力", "suggestion": "补充回归测试", "priority": "high"},
                    {"category": "沟通风格", "suggestion": "这一项尚未输出完
                """;

        runEvolution(response);

        String soul = Files.readString(tempDir.resolve("SOUL.md"));
        assertTrue(soul.contains("代码追踪链路清晰"));
        assertTrue(soul.contains("主动验证继承关系"));
        assertTrue(soul.contains("补充回归测试"));
        assertFalse(soul.contains("这一项尚未输出完"));
    }

    @Test
    void completeJsonStillParsesAllEvolutionSections() throws Exception {
        String response = """
                ```json
                {
                  "strengths": ["链路清晰"],
                  "weaknesses": ["缺少边界测试"],
                  "improvements": [{"category": "能力", "suggestion": "补测试", "priority": "medium"}],
                  "new_traits": [{"trait_name": "严谨", "description": "重视证据", "category": "能力"}]
                }
                ```
                """;

        runEvolution(response);

        String soul = Files.readString(tempDir.resolve("SOUL.md"));
        assertTrue(soul.contains("链路清晰"));
        assertTrue(soul.contains("补测试"));
        assertTrue(soul.contains("严谨"));
        assertTrue(soul.contains("重视证据"));
    }

    private void runEvolution(String response) {
        SoulEvolver evolver = new SoulEvolver(tempDir.toString(), new StubProvider(response), "test-model");
        List<Message> messages = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            messages.add(Message.user("message-" + i));
        }
        evolver.analyzeAndUpdate(messages, "test-session");
    }

    private static final class StubProvider implements LLMProvider {
        private final String response;

        private StubProvider(String response) {
            this.response = response;
        }

        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                String model, Map<String, Object> options) {
            return new LLMResponse(response);
        }

        @Override
        public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools,
                                      String model, Map<String, Object> options, StreamCallback callback) {
            return chat(messages, tools, model, options);
        }

        @Override
        public String getDefaultModel() {
            return "test-model";
        }

        @Override
        public String getName() {
            return "stub";
        }
    }
}
