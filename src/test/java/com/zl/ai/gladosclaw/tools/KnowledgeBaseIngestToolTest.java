package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.knowledge.IngestSource;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseCatalog;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseService;
import com.zl.ai.gladosclaw.security.OperationDescriptor;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.security.SecurityGuard;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("KnowledgeBaseIngestTool 测试")
class KnowledgeBaseIngestToolTest {

    @TempDir
    Path workspace;

    private KnowledgeBaseService readyService() {
        KnowledgeBaseService service = mock(KnowledgeBaseService.class);
        when(service.exists("kb1")).thenReturn(true);
        when(service.listKnowledgeBaseIds()).thenReturn(List.of("kb1"));
        when(service.networkEndpoints()).thenReturn(List.of("http://store:6333"));
        when(service.documents("kb1")).thenReturn(List.of());
        return service;
    }

    @Test
    @DisplayName("库名写错时返回真实候选，模型才能自己改正而不是重复同一个错名字")
    void unknownBaseListsCandidates() throws Exception {
        KnowledgeBaseService service = readyService();
        when(service.listKnowledgeBaseIds()).thenReturn(List.of("kb1", "项目资料"));
        KnowledgeBaseIngestTool tool = new KnowledgeBaseIngestTool(service);

        String error = tool.execute(Map.of("knowledge_base", "不存在的库", "text", "正文"));
        assertTrue(error.startsWith("错误:"), error);
        assertTrue(error.contains("不存在"), error);
        assertTrue(error.contains("项目资料"), "应列出可用知识库: " + error);
        verify(service, never()).ingest(anyString(), anyList());
    }

    @Test
    @DisplayName("参数校验：path 与 text 必须二选一")
    void rejectsPathAndTextTogetherOrNeither() {
        KnowledgeBaseIngestTool tool = new KnowledgeBaseIngestTool(readyService());

        String both = tool.execute(Map.of("knowledge_base", "kb1", "path", "a.md", "text", "x"));
        assertTrue(both.startsWith("错误:"), both);
        assertTrue(both.contains("二选一"), both);

        String neither = tool.execute(Map.of("knowledge_base", "kb1"));
        assertTrue(neither.startsWith("错误:"), neither);
        assertTrue(neither.contains("二选一"), neither);
    }

    @Test
    @DisplayName("限制：扩展名只允许 md/txt/markdown，文本 UTF-8 ≤900KB")
    void rejectsUnsupportedExtensionAndOversizeText() {
        KnowledgeBaseIngestTool tool = new KnowledgeBaseIngestTool(readyService());

        String badExtension = tool.execute(Map.of(
                "knowledge_base", "kb1", "path", "notes.pdf"));
        assertTrue(badExtension.startsWith("错误:"), badExtension);
        assertTrue(badExtension.contains(".md/.txt/.markdown"), badExtension);

        String tooLarge = tool.execute(Map.of(
                "knowledge_base", "kb1", "text", "x".repeat(900 * 1024 + 1)));
        assertTrue(tooLarge.startsWith("错误:"), tooLarge);
        assertTrue(tooLarge.contains("超过最大限制"), tooLarge);
    }

    @Test
    @DisplayName("限制：文件大于 900KB 时拒绝且不调用服务")
    void rejectsOversizeFile() throws Exception {
        KnowledgeBaseService service = readyService();
        Path file = workspace.resolve("big.md");
        Files.write(file, new byte[900 * 1024 + 1]);
        KnowledgeBaseIngestTool tool = new KnowledgeBaseIngestTool(service);
        tool.setExecutionWorkspace(workspace.toString());

        String result = tool.execute(Map.of(
                "knowledge_base", "kb1", "path", "big.md"));

        assertTrue(result.startsWith("错误:"), result);
        assertTrue(result.contains("文件过大"), result);
        verify(service, never()).ingest(anyString(), anyList());
    }

    @Test
    @DisplayName("路径穿越：扩展名校验基于规范化后的真实目标，且不调用写入服务")
    void rejectsTraversalThatHidesDisallowedExtension() throws Exception {
        KnowledgeBaseService service = readyService();
        KnowledgeBaseIngestTool tool = new KnowledgeBaseIngestTool(service);
        tool.setExecutionWorkspace(workspace.toString());

        String result = tool.execute(Map.of(
                "knowledge_base", "kb1", "path", "docs/a.md/../evil.pdf"));

        assertTrue(result.startsWith("错误:"), result);
        assertTrue(result.contains(".md/.txt/.markdown"), result);
        verify(service, never()).ingest(anyString(), anyList());
        verify(service, never()).replaceSource(anyString(), anyString(), any());
    }

    @Test
    @DisplayName("append：相对路径按 workspace 解析，source 使用规范化绝对路径")
    void appendByPathUsesAbsolutePathAsSource() throws Exception {
        KnowledgeBaseService service = readyService();
        when(service.ingest(eq("kb1"), anyList())).thenReturn(2);
        Path file = workspace.resolve("docs/guide.md");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "hello 知识库", StandardCharsets.UTF_8);

        KnowledgeBaseIngestTool tool = new KnowledgeBaseIngestTool(service);
        tool.setExecutionWorkspace(workspace.toString());
        String result = tool.execute(Map.of(
                "knowledge_base", "kb1", "path", "docs/guide.md", "title", "指南"));

        assertTrue(result.contains("入库成功（append）"), result);
        assertTrue(result.contains("写入 2 个分段"), result);
        String absolutePath = file.toAbsolutePath().normalize().toString();
        assertTrue(result.contains("source:" + absolutePath), result);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<IngestSource>> captor = ArgumentCaptor.forClass(List.class);
        verify(service).ingest(eq("kb1"), captor.capture());
        IngestSource source = captor.getValue().get(0);
        assertEquals("指南", source.title());
        assertEquals("hello 知识库", source.text());
        assertEquals(absolutePath, source.metadata().get("source"));
    }

    @Test
    @DisplayName("replace：source 精确匹配目标，返回新写入与旧分段清理数量")
    void replaceBySourceReportsChunkCounts() throws Exception {
        KnowledgeBaseService service = readyService();
        when(service.documents("kb1")).thenReturn(List.of(
                new KnowledgeBaseCatalog.DocumentEntry("旧标题", 3, 1L, "source:doc-1")));
        when(service.replaceSource(eq("kb1"), eq("source:doc-1"), any(IngestSource.class)))
                .thenReturn(new KnowledgeBaseService.ReplaceResult(2, 3));

        KnowledgeBaseIngestTool tool = new KnowledgeBaseIngestTool(service);
        String result = tool.execute(Map.of(
                "knowledge_base", "kb1", "text", "新内容", "source", "doc-1", "mode", "replace"));

        assertTrue(result.contains("替换成功（replace）"), result);
        assertTrue(result.contains("写入 2 个分段"), result);
        assertTrue(result.contains("清理旧分段 3 个"), result);
        assertTrue(result.contains("sourceKey: source:doc-1"), result);
    }

    @Test
    @DisplayName("replace：唯一 title 可定位目标")
    void replaceByUniqueTitle() throws Exception {
        KnowledgeBaseService service = readyService();
        when(service.documents("kb1")).thenReturn(List.of(
                new KnowledgeBaseCatalog.DocumentEntry("唯一标题", 1, 1L, "source:doc-1")));
        when(service.replaceSource(eq("kb1"), eq("source:doc-1"), any(IngestSource.class)))
                .thenReturn(new KnowledgeBaseService.ReplaceResult(1, 1));

        KnowledgeBaseIngestTool tool = new KnowledgeBaseIngestTool(service);
        String result = tool.execute(Map.of(
                "knowledge_base", "kb1", "text", "新内容", "title", "唯一标题", "mode", "replace"));

        assertTrue(result.contains("替换成功"), result);
        verify(service).replaceSource(eq("kb1"), eq("source:doc-1"), any(IngestSource.class));
    }

    @Test
    @DisplayName("replace：同标题多篇时返回歧义错误与候选 sourceKey")
    void replaceAmbiguousTitleReturnsCandidates() throws Exception {
        KnowledgeBaseService service = readyService();
        when(service.documents("kb1")).thenReturn(List.of(
                new KnowledgeBaseCatalog.DocumentEntry("同名", 1, 1L, "source:doc-a"),
                new KnowledgeBaseCatalog.DocumentEntry("同名", 1, 2L, "source:doc-b")));

        KnowledgeBaseIngestTool tool = new KnowledgeBaseIngestTool(service);
        String result = tool.execute(Map.of(
                "knowledge_base", "kb1", "text", "新内容", "title", "同名", "mode", "replace"));

        assertTrue(result.startsWith("错误:"), result);
        assertTrue(result.contains("不唯一"), result);
        assertTrue(result.contains("source:doc-a"), result);
        assertTrue(result.contains("source:doc-b"), result);
        verify(service, never()).replaceSource(anyString(), anyString(), any());
        verify(service, never()).ingest(anyString(), anyList());
    }

    @Test
    @DisplayName("replace：缺少 path/source/title 或目标不存在时明确报错且不写入")
    void replaceWithoutLocatorOrTargetFails() throws Exception {
        KnowledgeBaseService service = readyService();
        KnowledgeBaseIngestTool tool = new KnowledgeBaseIngestTool(service);

        String noLocator = tool.execute(Map.of(
                "knowledge_base", "kb1", "text", "新内容", "mode", "replace"));
        assertTrue(noLocator.startsWith("错误:"), noLocator);
        assertTrue(noLocator.contains("path、source 或 title"), noLocator);

        when(service.documents("kb1")).thenReturn(List.of(
                new KnowledgeBaseCatalog.DocumentEntry("旧标题", 1, 1L, "source:doc-1")));
        String notFound = tool.execute(Map.of(
                "knowledge_base", "kb1", "text", "新内容", "source", "missing", "mode", "replace"));
        assertTrue(notFound.startsWith("错误:"), notFound);
        assertTrue(notFound.contains("未找到要替换的文档"), notFound);
        assertTrue(notFound.contains("source:doc-1"), notFound);

        verify(service, never()).replaceSource(anyString(), anyString(), any());
        verify(service, never()).ingest(anyString(), anyList());
    }

    @Test
    @DisplayName("replace 目标不存在时在审批前直接报错，不请求审批也不写入")
    void replaceMissingTargetFailsBeforeApproval() throws Exception {
        KnowledgeBaseService service = readyService();
        when(service.documents("kb1")).thenReturn(List.of(
                new KnowledgeBaseCatalog.DocumentEntry("旧标题", 1, 1L, "source:doc-1")));

        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setApprovalMode(AgentSecurityConfig.ApprovalMode.FULL_AUTO);
        SecurityGuard guard = new SecurityGuard(workspace.toString(), config);
        SecurityApprovalService approvals = mock(SecurityApprovalService.class);

        KnowledgeBaseIngestTool tool = new KnowledgeBaseIngestTool(service, guard);
        tool.setApprovalService(approvals);
        tool.setApprovalSessionKey("web:default");
        String result = tool.execute(Map.of(
                "knowledge_base", "kb1", "text", "新内容", "source", "missing", "mode", "replace"));

        assertTrue(result.startsWith("错误:"), result);
        assertTrue(result.contains("未找到要替换的文档"), result);
        verify(approvals, never()).requestOperation(any(), any(), any(), any(), any(), any(),
                any(), any(), any());
        verify(service, never()).replaceSource(anyString(), anyString(), any());
        verify(service, never()).ingest(anyString(), anyList());
    }

    @Test
    @DisplayName("replace 在 FULL_AUTO 下仍以 forceConfirmation 请求人工审批")
    void replaceRequiresExplicitConfirmationEvenInFullAuto() throws Exception {
        KnowledgeBaseService service = readyService();
        when(service.documents("kb1")).thenReturn(List.of(
                new KnowledgeBaseCatalog.DocumentEntry("旧标题", 1, 1L, "source:doc-1")));
        when(service.replaceSource(eq("kb1"), eq("source:doc-1"), any(IngestSource.class)))
                .thenReturn(new KnowledgeBaseService.ReplaceResult(1, 1));

        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setApprovalMode(AgentSecurityConfig.ApprovalMode.FULL_AUTO);
        SecurityGuard guard = new SecurityGuard(workspace.toString(), config);
        SecurityApprovalService approvals = mock(SecurityApprovalService.class);

        KnowledgeBaseIngestTool tool = new KnowledgeBaseIngestTool(service, guard);
        tool.setApprovalService(approvals);
        tool.setApprovalSessionKey("web:default");
        String result = tool.execute(Map.of(
                "knowledge_base", "kb1", "text", "新内容", "source", "doc-1", "mode", "replace"));

        assertTrue(result.contains("替换成功"), result);
        ArgumentCaptor<OperationDescriptor> captor = ArgumentCaptor.forClass(OperationDescriptor.class);
        verify(approvals).requestOperation(any(), any(), captor.capture(), any(), any(), any(),
                any(), any(), any());
        OperationDescriptor descriptor = captor.getValue();
        assertTrue(descriptor.forceConfirmation(), "replace 必须强制人工确认");
        assertTrue(descriptor.delete());
        assertEquals(OperationDescriptor.OperationKind.NETWORK_REQUEST, descriptor.operationKind());
        assertEquals(OperationDescriptor.Risk.HIGH, descriptor.risk());
        assertEquals(List.of("http://store:6333"), descriptor.networkTargets());
    }

    @Test
    @DisplayName("无 securityGuard 时不触发审批也能正常执行")
    void executesWithoutSecurityGuard() throws Exception {
        KnowledgeBaseService service = readyService();
        when(service.ingest(eq("kb1"), anyList())).thenReturn(1);

        KnowledgeBaseIngestTool tool = new KnowledgeBaseIngestTool(service);
        String result = tool.execute(Map.of("knowledge_base", "kb1", "text", "内容"));

        assertTrue(result.contains("入库成功"), result);
        verify(service).ingest(eq("kb1"), anyList());
    }

    @Test
    @DisplayName("text 无 title/source 时不写 source 元数据（由服务回退正文哈希）")
    void textWithoutSourceLeavesMetadataEmpty() throws Exception {
        KnowledgeBaseService service = readyService();
        when(service.ingest(eq("kb1"), anyList())).thenReturn(1);

        KnowledgeBaseIngestTool tool = new KnowledgeBaseIngestTool(service);
        tool.execute(Map.of("knowledge_base", "kb1", "text", "content"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<IngestSource>> captor = ArgumentCaptor.forClass(List.class);
        verify(service).ingest(eq("kb1"), captor.capture());
        assertNull(captor.getValue().get(0).metadata().get("source"));
        assertFalse(captor.getValue().get(0).metadata().containsKey("source"));
    }
}
