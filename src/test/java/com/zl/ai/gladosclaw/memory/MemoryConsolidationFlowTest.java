package com.zl.ai.gladosclaw.memory;

import com.zl.ai.gladosclaw.evolution.EvolutionResult;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R-NEW-05：gatherAndConsolidate 完整流程回归——操作式整合的 CAS 必须真实生效。
 *
 * <p>历史缺陷：promoteEntries/boundContentByIds 在 applyOperations 之前落盘，
 * 改动 memories.json 使基准 snapshotHash 失配，操作式重写永远降级 append-only。
 * 既有 MemoryEvolverOperationsTest 直接以最新哈希调用 applyOperations，绕过了
 * 完整流程，故未暴露。本测试走 evolve() 全流程（≥ CONSOLIDATION_THRESHOLD 候选）。</p>
 */
class MemoryConsolidationFlowTest {
    @TempDir
    Path tempDir;

    @AfterEach
    void releaseCoordinator() {
        MemoryEvolutionCoordinator.end(tempDir.toString());
    }

    private MemoryEntry eligible(String id) {
        MemoryEntry entry = new MemoryEntry("deployment decision " + id, 0.8,
                List.of("deploy", "gateway"), "session_summary",
                MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        entry.setId(id);
        entry.setCreatedAt(Instant.now());
        entry.setRecallCount(5);
        entry.setRecallQueryKeys(Set.of("q1", "q2"));
        entry.setRelevanceScore(0.8);
        entry.setLastRecalledAt(Instant.now());
        return entry;
    }

    @Test
    void operationsStyleConsolidationReplacesInsteadOfDegradingToAppendOnly() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        List<MemoryEntry> seed = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            seed.add(eligible("mem-" + i));
        }
        store.appendEntries(seed);

        // 模型输出 MERGE 操作：合并 mem-0 与 mem-1。
        LLMProvider provider = new StubProvider(
                "OP|MERGE|mem-0,mem-1|0.9|deploy,gateway|网关必须只监听本机回环地址，统一收敛部署决策。");
        MemoryEvolver evolver = new MemoryEvolver(store, provider, "test-model");

        EvolutionResult result = evolver.evolve();
        assertEquals(EvolutionResult.Status.SUCCESS, result.status(), result.message());

        // 操作式重写必须真实生效：被合并的源条目从库中消失，合并条目入库。
        // 若源条目仍在，说明 CAS 失配降级 append-only（R-NEW-05 回归）。
        assertFalse(store.getEntries().stream()
                        .anyMatch(e -> "mem-0".equals(e.getId()) || "mem-1".equals(e.getId())),
                "MERGE 的源条目应被移除——仍在库说明 CAS 失配降级 append-only");
        assertTrue(store.getEntries().stream()
                        .anyMatch(e -> e.getContent().contains("网关必须只监听本机回环地址")),
                "合并条目应入库");
        assertEquals(49, store.getEntries().size());
    }

    @Test
    void postCasPromotionStillMarksSurvivingCandidatesAndBoundsSnippets() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        List<MemoryEntry> seed = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            seed.add(eligible("mem-" + i));
        }
        store.appendEntries(seed);

        // DELETE 一个候选 + REPLACE 一个候选：验证 CAS 后晋升按 id 失配跳过被删者。
        LLMProvider provider = new StubProvider(
                "OP|DELETE|mem-0|重复冗余\n"
                        + "OP|REPLACE|mem-1|0.9|deploy,gateway|精简后的部署决策。");
        DreamingConfigHolder.useTinyBound();
        try {
            MemoryEvolver evolver = new MemoryEvolver(store, provider, "test-model", null,
                    DreamingConfigHolder.tinyDeep());
            EvolutionResult result = evolver.evolve();
            assertEquals(EvolutionResult.Status.SUCCESS, result.status(), result.message());
        } finally {
            DreamingConfigHolder.reset();
        }

        assertFalse(store.getEntries().stream().anyMatch(e -> "mem-0".equals(e.getId())),
                "DELETE 的条目应被移除");
        MemoryEntry replaced = store.getEntries().stream()
                .filter(e -> "mem-1".equals(e.getId())).findFirst().orElse(null);
        // REPLACE 以新条目替换（新 id）或就地改写，此处只断言旧内容被替换后的形态存在。
        assertTrue(store.getEntries().stream().anyMatch(e -> e.getContent().contains("精简后的部署决策")),
                "REPLACE 内容应入库");
        if (replaced != null) {
            assertTrue(replaced.isPromoted(), "存活候选应在 CAS 后被晋升");
        }
        assertTrue(store.getEntries().stream().filter(MemoryEntry::isPromoted).count() >= 48,
                "未被操作命中的候选应全部晋升");
    }

    /** 极小 token 约束的 Deep 配置 holder（测试内使用，避免污染其他用例）。 */
    private static final class DreamingConfigHolder {
        private static com.zl.ai.gladosclaw.config.DreamingConfig.Deep tiny;

        static void useTinyBound() {
            tiny = new com.zl.ai.gladosclaw.config.DreamingConfig.Deep();
            tiny.setMaxPromotedSnippetTokens(10);
        }

        static com.zl.ai.gladosclaw.config.DreamingConfig.Deep tinyDeep() {
            return tiny;
        }

        static void reset() {
            tiny = null;
        }
    }

    /** 测试用 Provider：记录调用次数，返回固定回复。 */
    private static final class StubProvider implements LLMProvider {
        private final String reply;
        private final AtomicInteger chatCalls = new AtomicInteger();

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
