package com.zl.ai.gladosclaw.memory;

import com.zl.ai.gladosclaw.evolution.EvolutionResult;
import com.zl.ai.gladosclaw.evolution.EvolutionRunState;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** DR-04/05：evolve() 的结构化结果映射与状态持久化。 */
class MemoryEvolverStatusTest {

    @TempDir Path tempDir;

    private String workspace() {
        return tempDir.toString();
    }

    @AfterEach
    void cleanup() {
        MemoryEvolutionCoordinator.end(workspace());
    }

    @Test
    void providerMissingReturnsNoProvider() {
        MemoryEvolver evolver = new MemoryEvolver(new MemoryStore(workspace()), null, "test-model");
        EvolutionResult result = evolver.evolve();
        assertEquals(EvolutionResult.Status.NO_PROVIDER, result.status());
    }

    @Test
    void cooldownActiveReturnsSkippedCooldown() {
        long now = System.currentTimeMillis();
        EvolutionRunState.empty().withSuccess(now, "completed", "ok").save(workspace());

        MemoryEvolver evolver = new MemoryEvolver(new MemoryStore(workspace()),
                new StubProvider(""), "test-model");
        EvolutionResult result = evolver.evolve();
        assertEquals(EvolutionResult.Status.SKIPPED_COOLDOWN, result.status());
    }

    @Test
    void noNewEvidenceReturnsNoChanges() {
        MemoryEvolver evolver = new MemoryEvolver(new MemoryStore(workspace()),
                new StubProvider(""), "test-model");
        EvolutionResult result = evolver.evolve();
        assertEquals(EvolutionResult.Status.NO_CHANGES, result.status());
    }

    @Test
    void noEligibleCandidatesReturnsNoCandidates() {
        MemoryStore store = new MemoryStore(workspace());
        for (int i = 0; i < 6; i++) {
            store.addEntry("untrusted-" + i, 0.6, List.of("t"), "session_summary",
                    MemoryOrigin.UNTRUSTED, MemorySessionKind.UNKNOWN);
        }
        StubProvider provider = new StubProvider("TOPIC|t\n- p\nEND_TOPIC");
        MemoryEvolver evolver = new MemoryEvolver(store, provider, "test-model");

        EvolutionResult result = evolver.evolve();
        assertEquals(EvolutionResult.Status.NO_CANDIDATES, result.status());
        assertEquals(0, provider.chatCalls.get(), "gated-out candidates must not call the model");
    }

    @Test
    void successPersistsWatermarkAndCooldownAcrossInstances() {
        MemoryStore store = new MemoryStore(workspace());
        for (int i = 0; i < 6; i++) {
            store.appendEntries(List.of(eligible("id-" + i, Instant.now())));
        }
        StubProvider provider = new StubProvider("TOPIC|deploy\n- gateway on loopback\nEND_TOPIC");
        MemoryEvolver evolver = new MemoryEvolver(store, provider, "test-model");

        EvolutionResult result = evolver.evolve();
        assertEquals(EvolutionResult.Status.SUCCESS, result.status(), result.message());

        // 换一个实例（模拟模型热重载重建）：冷却与水位必须从持久化状态恢复
        MemoryEvolver rebuilt = new MemoryEvolver(new MemoryStore(workspace()), provider, "test-model");
        EvolutionResult second = rebuilt.evolve();
        assertEquals(EvolutionResult.Status.SKIPPED_COOLDOWN, second.status(),
                "rebuilt instance must reuse the persisted cooldown");
    }

    private MemoryEntry eligible(String id, Instant recalledAt) {
        MemoryEntry entry = new MemoryEntry("deployment decision " + id, 0.8, List.of("deploy", "gateway"),
                "session_summary", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        entry.setId(id);
        entry.setCreatedAt(recalledAt);
        entry.setRecallCount(5);
        entry.setRecallQueryKeys(Set.of("q1", "q2"));
        entry.setRelevanceScore(0.8);
        entry.setLastRecalledAt(recalledAt);
        return entry;
    }

    /** 测试用 Provider：记录调用次数，返回固定回复。 */
    private static final class StubProvider implements LLMProvider {
        private final String reply;
        final AtomicInteger chatCalls = new AtomicInteger();

        StubProvider(String reply) {
            this.reply = reply;
        }

        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                String model, Map<String, Object> options) {
            chatCalls.incrementAndGet();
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
}
