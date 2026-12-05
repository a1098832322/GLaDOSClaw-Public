package com.zl.ai.gladosclaw.memory.diary;

import com.zl.ai.gladosclaw.config.DreamingConfig;
import com.zl.ai.gladosclaw.memory.MemoryStore;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import com.zl.ai.gladosclaw.session.SessionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 需求 §15.1 DiarySensitiveDataRedactionTest：Token、密码、密钥与敏感路径不进入日记。
 */
class DiarySensitiveDataRedactionTest {

    @TempDir Path tempDir;

    private static final class EchoProvider implements LLMProvider {
        private final String reply;

        EchoProvider(String reply) {
            this.reply = reply;
        }

        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                String model, Map<String, Object> options) {
            return new LLMResponse(reply);
        }

        @Override
        public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools, String model,
                                      Map<String, Object> options, StreamCallback callback) {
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

    @Test
    void redactsCredentialShapes() {
        assertFalse(DiaryRedactor.redact("api_key=sk-abcdefghijklmnopqrstuvwxyz").contains("sk-abcdefghijklmnopqrstuvwxyz"));
        assertFalse(DiaryRedactor.redact("Authorization: Bearer abcdefghijklmnopqrst").contains("abcdefghijklmnopqrst"));
        assertFalse(DiaryRedactor.redact("Cookie: session=abcdef123456").contains("abcdef123456"));
        assertFalse(DiaryRedactor.redact("token: eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.abcdefghij")
                .contains("eyJhbGciOiJIUzI1NiJ9"));
        assertFalse(DiaryRedactor.redact("AKIAIOSFODNN7EXAMPLE").contains("AKIAIOSFODNN7EXAMPLE"));
        assertFalse(DiaryRedactor.redact("/Users/alice/.ssh/id_rsa").contains("id_rsa"));
    }

    @Test
    void redactsPrivateKeyBlocks() {
        String pem = "-----BEGIN RSA PRIVATE KEY-----\nMIIEowIBAAKCAQEA\n-----END RSA PRIVATE KEY-----";
        String redacted = DiaryRedactor.redact(pem);
        assertFalse(redacted.contains("MIIEowIBAAKCAQEA"));
        assertTrue(redacted.contains("私钥内容已脱敏"));
    }

    @Test
    void leavesOrdinaryTextAlone() {
        assertEquals("把网关绑到回环地址", DiaryRedactor.redact("把网关绑到回环地址"));
        assertNull(DiaryRedactor.redact(null));
    }

    @Test
    void credentialsInTheConversationNeverReachTheDiary() {
        SessionManager sessions = new SessionManager(tempDir.resolve("sessions").toString());
        sessions.addFullMessage("web:default",
                Message.user("把 api_key=sk-abcdefghijklmnopqrstuvwxyz 写进配置"));
        sessions.addFullMessage("web:default", Message.assistant("已写入。"));
        // 模型把凭据原样抄回：生成后的过滤必须兜住
        DailyDiaryService service = new DailyDiaryService(new MemoryStore(tempDir.toString()),
                sessions,
                new EchoProvider("DECISION|配置里用了 api_key=sk-abcdefghijklmnopqrstuvwxyz|web:default|1"),
                "test-model", "", new DreamingConfig.Diary());

        var outcome = service.generate(service.today(), true);

        String decision = outcome.diary().getDecisions().get(0).getContent();
        assertFalse(decision.contains("sk-abcdefghijklmnopqrstuvwxyz"));
    }

    @Test
    void credentialsAreRedactedBeforeBeingSentToTheModel() {
        SessionManager sessions = new SessionManager(tempDir.resolve("sessions").toString());
        sessions.addFullMessage("web:default",
                Message.user("password=supersecret123 这个别外传"));
        sessions.addFullMessage("web:default", Message.assistant("好的。"));
        final String[] seenPrompt = {""};
        LLMProvider capturing = new LLMProvider() {
            @Override
            public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                    String model, Map<String, Object> options) {
                seenPrompt[0] = String.valueOf(messages.get(0).getContent());
                return new LLMResponse("TOPIC|凭据处理|web:default|1");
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
                return "capturing";
            }
        };
        DailyDiaryService service = new DailyDiaryService(new MemoryStore(tempDir.toString()),
                sessions, capturing, "test-model", "", new DreamingConfig.Diary());

        service.generate(service.today(), true);

        assertFalse(seenPrompt[0].contains("supersecret123"),
                "凭据必须在送入模型之前就完成脱敏");
    }
}
