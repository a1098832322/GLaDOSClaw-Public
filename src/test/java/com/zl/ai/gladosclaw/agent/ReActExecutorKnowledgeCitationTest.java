package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseService;
import com.zl.ai.gladosclaw.knowledge.VectorHit;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolCall;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.KnowledgeBaseSearchTool;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("ReActExecutor 知识库引用提取（§17 KB-01/KB-03/KB-05）")
class ReActExecutorKnowledgeCitationTest {

    @TempDir
    Path workspace;

    private static final String TITLE_A = "甲文档";
    private static final String TITLE_B = "中间长文档";
    private static final String TITLE_C = "丙文档";

    private KnowledgeBaseSearchTool knowledgeTool() throws Exception {
        KnowledgeBaseService service = mock(KnowledgeBaseService.class);
        when(service.listKnowledgeBaseIds()).thenReturn(List.of("kb1"));
        when(service.exists("kb1")).thenReturn(true);
        when(service.retrieve("kb1", "查询", 0)).thenReturn(List.of(
                hit("d1", TITLE_A, 0.9, "甲正文"),
                hit("d2", TITLE_B, 0.8, "中间正文".repeat(10_000)),
                hit("d3", TITLE_C, 0.7, "丙正文")));
        return new KnowledgeBaseSearchTool(service);
    }

    private static VectorHit hit(String docId, String title, double score, String text) {
        Map<String, String> metadata = new HashMap<>();
        metadata.put("title", title);
        return new VectorHit(docId, (float) score, metadata, text);
    }

    private ReActExecutor executor(KnowledgeBaseSearchTool tool, LLMProvider provider) {
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool);
        return new ReActExecutor(provider, registry,
                new SessionManager(workspace.resolve("sessions").toString()),
                "model", "fixture", 3, 16384);
    }

    /**
     * 第一次返回工具调用，第二次返回不含任何来源的最终回答。
     * {@code capture} 在第二次调用时记录模型实际看到的上下文。
     */
    private static LLMProvider toolThenAnswerProvider(AtomicReference<List<Message>> capture) {
        AtomicInteger calls = new AtomicInteger();
        return new LLMProvider() {
            private LLMResponse next(List<Message> messages) {
                if (calls.getAndIncrement() == 0) {
                    LLMResponse response = new LLMResponse("");
                    response.setToolCalls(List.of(new ToolCall("call-1",
                            KnowledgeBaseSearchTool.NAME,
                            Map.of("query", "查询", "knowledge_base", "kb1"))));
                    return response;
                }
                capture.set(new ArrayList<>(messages));
                return new LLMResponse("回答正文，未主动标注来源。");
            }

            @Override
            public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                    String model, Map<String, Object> options) {
                return next(messages);
            }

            @Override
            public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools,
                                          String model, Map<String, Object> options,
                                          StreamCallback callback) {
                return next(messages);
            }

            @Override
            public String getDefaultModel() { return "model"; }

            @Override
            public String getName() { return "fixture"; }
        };
    }

    @Test
    @DisplayName("KB-03 长结果截断前提取：三条来源全部保留，模型看到全局编号")
    void longResultCitationsSurviveTruncation() throws Exception {
        AtomicReference<List<Message>> seenByModel = new AtomicReference<>();
        ReActExecutor executor = executor(knowledgeTool(), toolThenAnswerProvider(seenByModel));

        String result = executor.execute(
                new ArrayList<>(List.of(Message.user("查询资料"))), "kb-long");

        assertTrue(result.contains("**参考来源**"), result);
        assertTrue(result.contains("1. kb1 › " + TITLE_A), result);
        assertTrue(result.contains("2. kb1 › " + TITLE_B), "长结果中间的来源不能丢: " + result);
        assertTrue(result.contains("3. kb1 › " + TITLE_C), result);

        String toolContext = seenByModel.get().stream()
                .filter(m -> "tool".equals(m.getRole()))
                .map(Message::getContent)
                .findFirst().orElse("");
        assertFalse(toolContext.contains(KnowledgeBaseSearchTool.CITATION_FOOTER_PREFIX),
                "机器 footer 必须先 strip 再交给模型");
        assertTrue(toolContext.contains("[1] 来源: " + TITLE_A), toolContext);
        assertTrue(toolContext.contains("[2] 来源: " + TITLE_B), toolContext);
        assertTrue(toolContext.contains("[3] 来源: " + TITLE_C), toolContext);
        assertTrue(toolContext.contains("tool result truncated"), "长正文仍应按既有上限截断");
    }

    @Test
    @DisplayName("KB-03 流式路径同样从未截断结果提取引用")
    void longResultCitationsSurviveTruncationInStreamingPath() throws Exception {
        AtomicReference<List<Message>> seenByModel = new AtomicReference<>();
        ReActExecutor executor = executor(knowledgeTool(), toolThenAnswerProvider(seenByModel));

        String result = executor.executeStream(
                new ArrayList<>(List.of(Message.user("查询资料"))), "kb-long-stream",
                chunk -> { }, null);

        assertTrue(result.contains("**参考来源**"), result);
        assertTrue(result.contains("1. kb1 › " + TITLE_A), result);
        assertTrue(result.contains("2. kb1 › " + TITLE_B), result);
        assertTrue(result.contains("3. kb1 › " + TITLE_C), result);

        String toolContext = seenByModel.get().stream()
                .filter(m -> "tool".equals(m.getRole()))
                .map(Message::getContent)
                .findFirst().orElse("");
        assertFalse(toolContext.contains(KnowledgeBaseSearchTool.CITATION_FOOTER_PREFIX));
        assertTrue(toolContext.contains("[2] 来源: " + TITLE_B), toolContext);
    }

    @Test
    @DisplayName("两次连续检索：第二次来源获得新编号，最终列表 1=A、2=B")
    void consecutiveSearchesKeepGlobalNumbering() throws Exception {
        KnowledgeBaseService service = mock(KnowledgeBaseService.class);
        when(service.exists("kb1")).thenReturn(true);
        when(service.listKnowledgeBaseIds()).thenReturn(List.of("kb1"));
        when(service.retrieve("kb1", "查询", 0)).thenReturn(
                List.of(hit("a1", TITLE_A, 0.9, "甲正文")),
                List.of(hit("b1", TITLE_B, 0.9, "乙正文")));
        KnowledgeBaseSearchTool tool = new KnowledgeBaseSearchTool(service);

        AtomicInteger calls = new AtomicInteger();
        AtomicReference<List<Message>> seenByModel = new AtomicReference<>();
        LLMProvider provider = new LLMProvider() {
            private LLMResponse next(List<Message> messages) {
                int call = calls.getAndIncrement();
                if (call == 0 || call == 1) {
                    LLMResponse response = new LLMResponse("");
                    response.setToolCalls(List.of(new ToolCall("call-" + call,
                            KnowledgeBaseSearchTool.NAME,
                            Map.of("query", "查询", "knowledge_base", "kb1"))));
                    return response;
                }
                seenByModel.set(new ArrayList<>(messages));
                return new LLMResponse("回答正文。");
            }

            @Override
            public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                    String model, Map<String, Object> options) {
                return next(messages);
            }

            @Override
            public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools,
                                          String model, Map<String, Object> options,
                                          StreamCallback callback) {
                return next(messages);
            }

            @Override
            public String getDefaultModel() { return "model"; }

            @Override
            public String getName() { return "fixture"; }
        };
        ReActExecutor executor = executor(tool, provider);

        String result = executor.execute(
                new ArrayList<>(List.of(Message.user("查询资料"))), "kb-consecutive");

        List<String> toolContexts = seenByModel.get().stream()
                .filter(m -> "tool".equals(m.getRole()))
                .map(Message::getContent)
                .toList();
        assertTrue(toolContexts.size() >= 2, toolContexts.toString());
        assertTrue(toolContexts.get(0).contains("[1] 来源: " + TITLE_A), toolContexts.get(0));
        assertTrue(toolContexts.get(1).contains("[2] 来源: " + TITLE_B), toolContexts.get(1));
        assertFalse(toolContexts.get(1).contains("[1] 来源: " + TITLE_B),
                "第二次检索必须使用新的全局编号: " + toolContexts.get(1));
        assertTrue(result.contains("1. kb1 › " + TITLE_A), result);
        assertTrue(result.contains("2. kb1 › " + TITLE_B), result);
    }

    private static VectorHit docHit(String chunkDocId, String title, String relativePath,
                                    String documentId, double score, String text) {
        Map<String, String> metadata = new HashMap<>();
        metadata.put("title", title);
        metadata.put("relativePath", relativePath);
        metadata.put("documentId", documentId);
        metadata.put("sourceKey", "doc:" + documentId);
        return new VectorHit(chunkDocId, (float) score, metadata, text);
    }

    @Test
    @DisplayName("FR-R02 同名不同文档各自编号，来源列表各占一条并显示路径")
    void sameTitledDocumentsGetDistinctNumbersAndSources() throws Exception {
        KnowledgeBaseService service = mock(KnowledgeBaseService.class);
        when(service.exists("kb1")).thenReturn(true);
        when(service.listKnowledgeBaseIds()).thenReturn(List.of("kb1"));
        when(service.retrieve("kb1", "查询", 0)).thenReturn(List.of(
                docHit("c1", "README.md", "guide/a/README.md", "doc_aaa", 0.9, "甲正文"),
                docHit("c2", "README.md", "guide/b/README.md", "doc_bbb", 0.8, "乙正文")));

        AtomicReference<List<Message>> seenByModel = new AtomicReference<>();
        ReActExecutor executor = executor(new KnowledgeBaseSearchTool(service),
                toolThenAnswerProvider(seenByModel));

        String result = executor.execute(
                new ArrayList<>(List.of(Message.user("查询资料"))), "kb-same-title");

        assertTrue(result.contains("1. kb1 › guide/a/README.md"), result);
        assertTrue(result.contains("2. kb1 › guide/b/README.md"), result);

        List<KnowledgeCitationSupport.Source> sources = executor.getTurnKnowledgeSources();
        assertEquals(2, sources.size(), sources.toString());
        assertEquals("kb1 › doc_aaa", sources.get(0).identityKey());
        assertEquals("kb1 › doc_bbb", sources.get(1).identityKey());
        assertEquals("kb1 › guide/a/README.md", sources.get(0).citation());
    }

    @Test
    @DisplayName("FR-R02 同一文档多分段共用一个编号，摘录合并")
    void sameDocumentChunksShareOneNumberAndMergeExcerpt() throws Exception {
        KnowledgeBaseService service = mock(KnowledgeBaseService.class);
        when(service.exists("kb1")).thenReturn(true);
        when(service.listKnowledgeBaseIds()).thenReturn(List.of("kb1"));
        when(service.retrieve("kb1", "查询", 0)).thenReturn(List.of(
                docHit("c1", "README.md", "guide/a/README.md", "doc_aaa", 0.9, "第一段内容"),
                docHit("c2", "README.md", "guide/a/README.md", "doc_aaa", 0.8, "第二段内容")));

        AtomicReference<List<Message>> seenByModel = new AtomicReference<>();
        ReActExecutor executor = executor(new KnowledgeBaseSearchTool(service),
                toolThenAnswerProvider(seenByModel));

        String result = executor.execute(
                new ArrayList<>(List.of(Message.user("查询资料"))), "kb-same-doc");

        assertTrue(result.contains("1. kb1 › guide/a/README.md"), result);
        assertFalse(result.contains("2. kb1 › guide/a/README.md"),
                "同一文档的分段必须共用一个编号: " + result);

        List<KnowledgeCitationSupport.Source> sources = executor.getTurnKnowledgeSources();
        assertEquals(1, sources.size(), sources.toString());
        assertTrue(sources.get(0).excerpt().contains("第一段内容"), sources.get(0).excerpt());
        assertTrue(sources.get(0).excerpt().contains("第二段内容"), sources.get(0).excerpt());

        String toolContext = seenByModel.get().stream()
                .filter(m -> "tool".equals(m.getRole()))
                .map(Message::getContent)
                .findFirst().orElse("");
        assertTrue(toolContext.contains("[1] 来源: README.md"), toolContext);
        assertFalse(toolContext.contains("[2] 来源: README.md"),
                "两段都应重编号为同一个全局编号: " + toolContext);
    }

    @Test
    @DisplayName("KB-05 Token 预算耗尽时不追加命中来源，访问器也返回空")
    void tokenBudgetExhaustionSuppressesCitationFallback() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        LLMProvider provider = new LLMProvider() {
            @Override
            public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                    String model, Map<String, Object> options) {
                LLMResponse response;
                if (calls.getAndIncrement() == 0) {
                    response = new LLMResponse("");
                    response.setToolCalls(List.of(new ToolCall("call-1",
                            KnowledgeBaseSearchTool.NAME,
                            Map.of("query", "查询", "knowledge_base", "kb1"))));
                    response.setUsage(new LLMResponse.UsageInfo(5, 5, 10));
                } else {
                    response = new LLMResponse("答案");
                    response.setUsage(new LLMResponse.UsageInfo(200, 200, 400));
                }
                return response;
            }

            @Override
            public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools,
                                          String model, Map<String, Object> options,
                                          StreamCallback callback) {
                return chat(messages, tools, model, options);
            }

            @Override
            public String getDefaultModel() { return "model"; }

            @Override
            public String getName() { return "fixture"; }
        };
        ReActExecutor executor = executor(knowledgeTool(), provider);
        AtomicLong consumed = new AtomicLong();
        executor.setTokenBudgetController(tokens -> consumed.addAndGet(tokens) <= 50);

        String result = executor.execute(
                new ArrayList<>(List.of(Message.user("查询资料"))), "kb-budget");

        assertTrue(result.contains("Token 预算"), result);
        assertFalse(result.contains("**参考来源**"), "预算耗尽不是检索结果的自然产出: " + result);
        assertTrue(executor.getTurnKnowledgeCitations().isEmpty(),
                "被抑制时 Stop hook 重收口也必须拿到空来源");
        assertTrue(executor.getTurnKnowledgeSources().isEmpty(),
                "被抑制时编号来源也必须为空");
    }
}
