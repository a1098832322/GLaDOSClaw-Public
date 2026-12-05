package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseCatalog;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseService;
import com.zl.ai.gladosclaw.security.OperationDescriptor;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.security.SecurityGuard;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("KnowledgeBaseDeleteDocumentTool 测试")
class KnowledgeBaseDeleteDocumentToolTest {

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
    @DisplayName("参数校验：source 与 title 至少提供一个")
    void requiresSourceOrTitle() {
        KnowledgeBaseDeleteDocumentTool tool =
                new KnowledgeBaseDeleteDocumentTool(readyService());

        String result = tool.execute(Map.of("knowledge_base", "kb1"));

        assertTrue(result.startsWith("错误:"), result);
        assertTrue(result.contains("至少提供一个"), result);
    }

    @Test
    @DisplayName("按 sourceKey 删除并返回标题/来源/分段数")
    void deletesBySourceKey() throws Exception {
        KnowledgeBaseService service = readyService();
        when(service.documents("kb1")).thenReturn(List.of(
                new KnowledgeBaseCatalog.DocumentEntry("待删除文档", 3, 1L, "source:doc-1")));
        when(service.deleteDocument("kb1", "source:doc-1")).thenReturn(3);

        KnowledgeBaseDeleteDocumentTool tool = new KnowledgeBaseDeleteDocumentTool(service);
        String result = tool.execute(Map.of(
                "knowledge_base", "kb1", "source", "source:doc-1"));

        assertTrue(result.contains("待删除文档"), result);
        assertTrue(result.contains("source:doc-1"), result);
        assertTrue(result.contains("共 3 个分段"), result);
        verify(service).deleteDocument("kb1", "source:doc-1");
    }

    @Test
    @DisplayName("source 可匹配冒号后的裸值（如绝对路径）")
    void matchesBareValueAfterPrefix() throws Exception {
        KnowledgeBaseService service = readyService();
        String absolutePath = workspace.resolve("docs/a.md").toAbsolutePath().normalize().toString();
        when(service.documents("kb1")).thenReturn(List.of(
                new KnowledgeBaseCatalog.DocumentEntry("A", 1, 1L, "source:" + absolutePath)));
        when(service.deleteDocument("kb1", "source:" + absolutePath)).thenReturn(1);

        KnowledgeBaseDeleteDocumentTool tool = new KnowledgeBaseDeleteDocumentTool(service);
        String result = tool.execute(Map.of(
                "knowledge_base", "kb1", "source", absolutePath));

        assertTrue(result.contains("已删除"), result);
        verify(service).deleteDocument("kb1", "source:" + absolutePath);
    }

    @Test
    @DisplayName("title 匹配必须唯一，多篇时返回候选且不删除")
    void ambiguousTitleReturnsCandidates() throws Exception {
        KnowledgeBaseService service = readyService();
        when(service.documents("kb1")).thenReturn(List.of(
                new KnowledgeBaseCatalog.DocumentEntry("同名", 1, 1L, "source:doc-a"),
                new KnowledgeBaseCatalog.DocumentEntry("同名", 1, 2L, "source:doc-b")));

        KnowledgeBaseDeleteDocumentTool tool = new KnowledgeBaseDeleteDocumentTool(service);
        String result = tool.execute(Map.of("knowledge_base", "kb1", "title", "同名"));

        assertTrue(result.startsWith("错误:"), result);
        assertTrue(result.contains("不唯一"), result);
        assertTrue(result.contains("source:doc-a"), result);
        assertTrue(result.contains("source:doc-b"), result);
        verify(service, never()).deleteDocument(anyString(), anyString());
    }

    @Test
    @DisplayName("source/title 未命中时返回错误与候选")
    void notFoundReturnsCandidates() throws Exception {
        KnowledgeBaseService service = readyService();
        when(service.documents("kb1")).thenReturn(List.of(
                new KnowledgeBaseCatalog.DocumentEntry("已有文档", 1, 1L, "source:doc-1")));

        KnowledgeBaseDeleteDocumentTool tool = new KnowledgeBaseDeleteDocumentTool(service);
        String bySource = tool.execute(Map.of(
                "knowledge_base", "kb1", "source", "source:missing"));
        assertTrue(bySource.startsWith("错误:"), bySource);
        assertTrue(bySource.contains("候选"), bySource);
        assertTrue(bySource.contains("source:doc-1"), bySource);

        String byTitle = tool.execute(Map.of(
                "knowledge_base", "kb1", "title", "不存在的标题"));
        assertTrue(byTitle.startsWith("错误:"), byTitle);
        assertTrue(byTitle.contains("已有文档"), byTitle);
        verify(service, never()).deleteDocument(anyString(), anyString());
    }

    @Test
    @DisplayName("无 securityGuard 时正常执行")
    void executesWithoutSecurityGuard() throws Exception {
        KnowledgeBaseService service = readyService();
        when(service.documents("kb1")).thenReturn(List.of(
                new KnowledgeBaseCatalog.DocumentEntry("文档", 2, 1L, "source:doc-1")));
        when(service.deleteDocument("kb1", "source:doc-1")).thenReturn(2);

        KnowledgeBaseDeleteDocumentTool tool = new KnowledgeBaseDeleteDocumentTool(service);
        String result = tool.execute(Map.of("knowledge_base", "kb1", "source", "doc-1"));

        assertTrue(result.contains("已删除"), result);
        verify(service).deleteDocument("kb1", "source:doc-1");
    }

    @Test
    @DisplayName("删除在 FULL_AUTO 下仍以 forceConfirmation 请求人工审批")
    void deleteRequiresExplicitConfirmationEvenInFullAuto() throws Exception {
        KnowledgeBaseService service = readyService();
        when(service.documents("kb1")).thenReturn(List.of(
                new KnowledgeBaseCatalog.DocumentEntry("文档", 1, 1L, "source:doc-1")));
        when(service.deleteDocument("kb1", "source:doc-1")).thenReturn(1);

        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setApprovalMode(AgentSecurityConfig.ApprovalMode.FULL_AUTO);
        SecurityGuard guard = new SecurityGuard(workspace.toString(), config);
        SecurityApprovalService approvals = mock(SecurityApprovalService.class);

        KnowledgeBaseDeleteDocumentTool tool =
                new KnowledgeBaseDeleteDocumentTool(service, guard);
        tool.setApprovalService(approvals);
        tool.setApprovalSessionKey("web:default");
        String result = tool.execute(Map.of("knowledge_base", "kb1", "source", "source:doc-1"));

        assertTrue(result.contains("已删除"), result);
        ArgumentCaptor<OperationDescriptor> captor = ArgumentCaptor.forClass(OperationDescriptor.class);
        verify(approvals).requestOperation(any(), any(), captor.capture(), any(), any(), any(),
                any(), any(), any());
        OperationDescriptor descriptor = captor.getValue();
        assertTrue(descriptor.forceConfirmation(), "文档删除必须强制人工确认");
        assertTrue(descriptor.delete());
        assertEquals(OperationDescriptor.Risk.HIGH, descriptor.risk());
        assertEquals(OperationDescriptor.OperationKind.NETWORK_REQUEST, descriptor.operationKind());
        assertEquals(List.of("http://store:6333"), descriptor.networkTargets());
    }
}
