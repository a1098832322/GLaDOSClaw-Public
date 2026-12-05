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

/**
 * 读取工具测试。
 *
 * <p>刻意用<b>本地索引轨</b>（无向量库、无 embedding）搭服务：读取正文的能力本来就不该
 * 依赖外部服务，用真实服务跑一遍比给 service 打桩更能证明这一点。</p>
 */
@DisplayName("KnowledgeBaseReadTool 测试")
class KnowledgeBaseReadToolTest {

    private KnowledgeBaseService service;
    private KnowledgeBaseReadTool tool;

    @BeforeEach
    void setUp() throws Exception {
        KnowledgeBaseConfig config = new KnowledgeBaseConfig();
        service = new KnowledgeBaseService(config,
                new VectorStoreHolder(null, "fp-test-" + System.nanoTime()), new NoopEmbedding());
        service.createBase("notes", null, KnowledgeBaseCatalog.BACKEND_LOCAL);
        service.ingest("notes", List.of(new IngestSource("架构说明", "本地索引轨不调用向量化模型，只写 kwi 倒排索引。")));
        tool = new KnowledgeBaseReadTool(service);
    }

    @Test
    @DisplayName("execute: 按标题定位并返回正文，超出末尾时标注已到末尾")
    void execute_ReadsByTitle() {
        String result = tool.execute(Map.of("knowledge_base", "notes", "document", "架构说明"));

        assertTrue(result.contains("架构说明"), result);
        assertTrue(result.contains("kwi"), "必须返回正文内容而非仅元信息");
        assertTrue(result.contains("已到末尾"), result);
    }

    @Test
    @DisplayName("execute: 知识库不存在或文档参数缺失时返回错误文本，不抛异常")
    void execute_ReturnsErrorTextInsteadOfThrowing() {
        assertTrue(tool.execute(Map.of("knowledge_base", "nope", "document", "x")).startsWith("错误:"));
        assertTrue(tool.execute(Map.of("knowledge_base", "notes")).contains("document"));
        assertTrue(tool.execute(Map.of("knowledge_base", "notes", "document", "没有这篇"))
                .startsWith("错误:"));
    }

    @Test
    @DisplayName("parameters: 已创建知识库进入 enum，document 为必填")
    void parameters_DeclaresEnumAndRequired() {
        @SuppressWarnings("unchecked")
        Map<String, Object> properties = (Map<String, Object>) tool.parameters().get("properties");
        @SuppressWarnings("unchecked")
        Map<String, Object> kbParam = (Map<String, Object>) properties.get("knowledge_base");

        assertArrayEquals(new String[]{"notes"}, (String[]) kbParam.get("enum"));
        assertArrayEquals(new String[]{"knowledge_base", "document"},
                (String[]) tool.parameters().get("required"));
    }

    @Test
    @DisplayName("能力声明: knowledge_base_read 只读、不走网络（因此不需要沙箱）")
    void capability_DeclaresReadOnlyWithoutNetwork() {
        ToolCapability capability = ToolCapability.forBuiltIn(KnowledgeBaseReadTool.NAME);

        assertTrue(capability.declared());
        assertEquals(List.of("read"), capability.capabilities());
        assertEquals(ToolCapability.SideEffectType.READ_ONLY, capability.sideEffectType());
        assertEquals(ToolCapability.NetworkBehavior.NONE, capability.networkBehavior());
    }

    /** 读取路径不应该碰 embedding：被调用即失败，确保"零外部依赖"不是口头承诺。 */
    private static final class NoopEmbedding implements EmbeddingProvider {
        @Override
        public String protocol() {
            return "noop";
        }

        @Override
        public List<float[]> embed(List<String> texts) {
            throw new AssertionError("知识库读取不应调用 embedding");
        }

        @Override
        public int dimension() {
            return 3;
        }

        @Override
        public void validate() {
        }
    }
}
