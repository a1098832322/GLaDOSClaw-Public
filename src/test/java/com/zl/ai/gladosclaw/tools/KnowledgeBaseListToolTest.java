package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.knowledge.IngestSource;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseCatalog;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseConfig;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseService;
import com.zl.ai.gladosclaw.knowledge.VectorStoreHolder;
import com.zl.ai.gladosclaw.knowledge.embedding.EmbeddingProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("KnowledgeBaseListTool 测试")
class KnowledgeBaseListToolTest {

    private KnowledgeBaseService service;
    private KnowledgeBaseListTool tool;

    @BeforeEach
    void setUp() throws Exception {
        KnowledgeBaseConfig config = new KnowledgeBaseConfig();
        service = new KnowledgeBaseService(config,
                new VectorStoreHolder(null, "fp-test-" + System.nanoTime()), new NoopEmbedding());
        service.createBase("notes", null, KnowledgeBaseCatalog.BACKEND_LOCAL);
        service.ingest("notes", List.of(new IngestSource("架构说明", "本地索引轨只写 kwi 倒排索引。")));
        tool = new KnowledgeBaseListTool(service);
    }

    @Test
    @DisplayName("execute: 不带参数时列出全部知识库及其文档数")
    void execute_ListsAllKnowledgeBases() {
        String result = tool.execute(Map.of());

        assertTrue(result.contains("notes"), result);
        assertTrue(result.contains("本地索引"), "清单要能看出该库走的是哪条轨");
        assertTrue(result.contains("1 篇文档"), result);
    }

    @Test
    @DisplayName("execute: 指定知识库时列出文档，且带上可供 read 使用的 documentId")
    void execute_ListsDocumentsWithDocumentId() {
        String result = tool.execute(Map.of("knowledge_base", "notes"));

        assertTrue(result.contains("架构说明"), result);
        assertTrue(result.contains("documentId"), result);
        assertTrue(result.contains("分段: 1"), result);
    }

    @Test
    @DisplayName("execute: 知识库不存在时返回错误文本并提示现有库名")
    void execute_UnknownKnowledgeBaseReturnsError() {
        String result = tool.execute(Map.of("knowledge_base", "nope"));

        assertTrue(result.startsWith("错误:"), result);
        assertTrue(result.contains("notes"), "错误信息要给出可选项，模型才能自我纠正");
    }

    @Test
    @DisplayName("parameters: 全部参数可选（无参即列出全部知识库）")
    void parameters_NothingRequired() {
        assertArrayEquals(new String[0], (String[]) tool.parameters().get("required"));
    }

    @Test
    @DisplayName("能力声明: knowledge_base_list 只读、不走网络")
    void capability_DeclaresReadOnlyWithoutNetwork() {
        ToolCapability capability = ToolCapability.forBuiltIn(KnowledgeBaseListTool.NAME);

        assertTrue(capability.declared());
        assertEquals(List.of("read"), capability.capabilities());
        assertEquals(ToolCapability.SideEffectType.READ_ONLY, capability.sideEffectType());
        assertEquals(ToolCapability.NetworkBehavior.NONE, capability.networkBehavior());
    }

    private static final class NoopEmbedding implements EmbeddingProvider {
        @Override public String protocol() { return "noop"; }

        @Override public List<float[]> embed(List<String> texts) {
            throw new AssertionError("清单不应该调用 embedding");
        }

        @Override public int dimension() { return 3; }

        @Override public void validate() { }
    }
}
