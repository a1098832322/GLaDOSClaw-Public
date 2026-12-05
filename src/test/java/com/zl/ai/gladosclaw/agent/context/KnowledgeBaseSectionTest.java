package com.zl.ai.gladosclaw.agent.context;

import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseCatalog;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseService;
import com.zl.ai.gladosclaw.multiagent.ExpertIdentityService;
import com.zl.ai.gladosclaw.tools.KnowledgeBaseSearchTool;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("KnowledgeBaseSection 测试")
class KnowledgeBaseSectionTest {

    private static SectionContext context() {
        return new SectionContext(null, "/tmp", 0, null, null, null, null, "", "", "", "");
    }

    @Test
    @DisplayName("T-01 service 未就绪/无库/supplier null 时返回空字符串")
    void build_ReturnsEmptyWhenServiceUnavailable() {
        assertEquals("", new KnowledgeBaseSection(null).build(context()));
        assertEquals("", new KnowledgeBaseSection(() -> null).build(context()));

        KnowledgeBaseService notReady = mock(KnowledgeBaseService.class);
        when(notReady.isReady()).thenReturn(false);
        assertEquals("", new KnowledgeBaseSection(() -> notReady).build(context()));

        KnowledgeBaseService noKbs = mock(KnowledgeBaseService.class);
        when(noKbs.isReady()).thenReturn(true);
        when(noKbs.listKnowledgeBaseIds()).thenReturn(List.of());
        assertEquals("", new KnowledgeBaseSection(() -> noKbs).build(context()));
    }

    @Test
    @DisplayName("T-02 正常渲染包含库名、文档标题与引用规则")
    void build_RendersKnowledgeBasesDocumentsAndReferenceRules() {
        KnowledgeBaseService service = mock(KnowledgeBaseService.class);
        when(service.isReady()).thenReturn(true);
        when(service.listKnowledgeBaseIds()).thenReturn(List.of("kb1"));
        when(service.documents("kb1")).thenReturn(List.of(
                new KnowledgeBaseCatalog.DocumentEntry("世界项目分析报告", 3, 1L)));

        String output = new KnowledgeBaseSection(() -> service).build(context());

        assertTrue(output.contains("# 本地知识库"));
        assertTrue(output.contains("- 「kb1」（1 篇文档）"));
        assertTrue(output.contains("  - 世界项目分析报告"));
        assertTrue(output.contains("## 引用规则"));
        assertTrue(output.contains("摘录编号"), output);
        assertTrue(output.contains("[1]"), output);
        assertTrue(output.contains("[1][2]"), output);
        assertFalse(output.contains("[来源：知识库名 › 文档标题]"), "引用协议已升级为数字编号");
        assertTrue(output.contains("knowledge_base_search"));
        assertTrue(output.contains("knowledge_base_read"), "目录要指向读取工具，否则只知道有文档");
        assertTrue(output.contains("knowledge_base_list"));
        assertTrue(output.contains("knowledge_base_ingest"), "应说明写入工具只在用户明确要求时使用");
        assertTrue(output.contains("knowledge_base_delete_document"));
        assertTrue(output.contains("存进知识库"), "要给出用户实际会说的触发说法");
        assertTrue(output.contains("不要自己挑一个"), "多个库且未指定时应先问用户");
        assertTrue(output.contains("会请求用户审批/确认"), output);
    }

    @Test
    @DisplayName("T-02b 仅本地索引轨（无向量库）时目录照常注入")
    void build_InjectsCatalogForLocalOnlyBackend() {
        // 3.0.x 默认实现：没有向量库/embedding 也必须注入目录，否则本地库对模型等于不存在。
        KnowledgeBaseService localOnly = mock(KnowledgeBaseService.class);
        when(localOnly.isReady()).thenReturn(true);
        when(localOnly.vectorReady()).thenReturn(false);
        when(localOnly.listKnowledgeBaseIds()).thenReturn(List.of("notes"));
        when(localOnly.documents("notes")).thenReturn(List.of(
                new KnowledgeBaseCatalog.DocumentEntry("本地笔记", 2, 1L)));

        String output = new KnowledgeBaseSection(() -> localOnly).build(context());

        assertTrue(output.contains("- 「notes」（1 篇文档）"), output);
        assertTrue(output.contains("  - 本地笔记"), output);
        assertTrue(output.contains("## 引用规则"));
    }

    @Test
    @DisplayName("T-03 单库 25 篇只列前 20 篇并提示另 5 篇未列出")
    void build_TruncatesDocumentsPerKnowledgeBase() {
        KnowledgeBaseService service = mock(KnowledgeBaseService.class);
        when(service.isReady()).thenReturn(true);
        when(service.listKnowledgeBaseIds()).thenReturn(List.of("kb1"));
        List<KnowledgeBaseCatalog.DocumentEntry> documents = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            documents.add(new KnowledgeBaseCatalog.DocumentEntry("doc-" + i, 1, i));
        }
        when(service.documents("kb1")).thenReturn(documents);

        String output = new KnowledgeBaseSection(() -> service).build(context());

        assertTrue(output.contains("- 「kb1」（25 篇文档，列出前 20 篇）"));
        assertTrue(output.contains("  - doc-19"));
        assertFalse(output.contains("  - doc-20"));
        assertTrue(output.contains("另 5 篇未列出"));
    }

    @Test
    @DisplayName("T-04 12 个库只列 10 个并提示另有 2 个未列出")
    void build_TruncatesKnowledgeBaseCount() {
        KnowledgeBaseService service = mock(KnowledgeBaseService.class);
        when(service.isReady()).thenReturn(true);
        when(service.listKnowledgeBaseIds()).thenReturn(
                IntStream.rangeClosed(1, 12).mapToObj(i -> "kb" + i).toList());
        when(service.documents(anyString())).thenReturn(List.of());

        String output = new KnowledgeBaseSection(() -> service).build(context());

        assertTrue(output.contains("- 「kb10」（文档清单未登记，可直接检索）"));
        assertFalse(output.contains("kb11"));
        assertFalse(output.contains("kb12"));
        assertTrue(output.contains("另有 2 个知识库未列出"));
    }

    @Test
    @DisplayName("T-05 标题含换行/#/控制字符时输出单行且无 Markdown 前缀")
    void build_SanitizesDocumentTitles() {
        KnowledgeBaseService service = mock(KnowledgeBaseService.class);
        when(service.isReady()).thenReturn(true);
        when(service.listKnowledgeBaseIds()).thenReturn(List.of("kb1"));
        when(service.documents("kb1")).thenReturn(List.of(
                new KnowledgeBaseCatalog.DocumentEntry("## 标题\n第二段\u0001", 1, 1L)));

        String output = new KnowledgeBaseSection(() -> service).build(context());

        assertTrue(output.contains("  - 标题 第二段"));
        assertFalse(output.contains("\u0001"));
        assertFalse(output.contains("  - ## 标题"));
    }

    @Test
    @DisplayName("KB-07 kbId 不做 60 字截断，必须与工具 enum 完全一致")
    void build_KeepsFullKbIdForToolEnumConsistency() {
        String kbId = "kb-" + "长".repeat(80);
        KnowledgeBaseService service = mock(KnowledgeBaseService.class);
        when(service.isReady()).thenReturn(true);
        when(service.listKnowledgeBaseIds()).thenReturn(List.of(kbId));
        when(service.documents(kbId)).thenReturn(List.of());

        String output = new KnowledgeBaseSection(() -> service).build(context());

        assertTrue(output.contains("- 「" + kbId + "」"), "kbId 应完整保留: " + output);
        assertFalse(output.contains("…"), "kbId 不应追加截断省略号");
    }

    @Test
    @DisplayName("KB-07 专家 allowedTools 明确不含 KB 工具时整段不注入")
    void build_SkipsWhenExpertDisallowsKnowledgeSearch() {
        KnowledgeBaseService service = mock(KnowledgeBaseService.class);
        when(service.isReady()).thenReturn(true);
        when(service.listKnowledgeBaseIds()).thenReturn(List.of("kb1"));
        when(service.documents("kb1")).thenReturn(List.of());

        try (ExpertIdentityScope.Reclaim ignored = ExpertIdentityScope.install(
                expertView(List.of("read_file", "search_code")))) {
            assertEquals("", new KnowledgeBaseSection(() -> service).build(context()));
        }
    }

    @Test
    @DisplayName("KB-07 专家 allowedTools 含 KB 工具或无限制时照常注入")
    void build_InjectsWhenExpertAllowsOrHasNoRestrictions() {
        KnowledgeBaseService service = mock(KnowledgeBaseService.class);
        when(service.isReady()).thenReturn(true);
        when(service.listKnowledgeBaseIds()).thenReturn(List.of("kb1"));
        when(service.documents("kb1")).thenReturn(List.of());

        try (ExpertIdentityScope.Reclaim ignored = ExpertIdentityScope.install(
                expertView(List.of(KnowledgeBaseSearchTool.NAME)))) {
            assertTrue(new KnowledgeBaseSection(() -> service).build(context())
                    .contains("# 本地知识库"));
        }
        try (ExpertIdentityScope.Reclaim ignored = ExpertIdentityScope.install(
                expertView(List.of()))) {
            assertTrue(new KnowledgeBaseSection(() -> service).build(context())
                    .contains("# 本地知识库"), "空 allowedTools 表示不限制");
        }
        try (ExpertIdentityScope.Reclaim ignored = ExpertIdentityScope.install(
                expertView(null))) {
            assertTrue(new KnowledgeBaseSection(() -> service).build(context())
                    .contains("# 本地知识库"), "null allowedTools 表示不限制");
        }
    }

    private static ExpertIdentityService.ExpertView expertView(List<String> allowedTools) {
        return new ExpertIdentityService.ExpertView(
                "e1", "专家", "描述", "system prompt", "v1", "provider", "model", allowedTools);
    }
}
