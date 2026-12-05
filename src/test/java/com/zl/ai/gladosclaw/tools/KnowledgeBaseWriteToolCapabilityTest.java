package com.zl.ai.gladosclaw.tools;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("知识库写工具能力声明测试")
class KnowledgeBaseWriteToolCapabilityTest {

    @Test
    @DisplayName("knowledge_base_ingest 已声明 network/read/write + FILE_WRITE + GUARDED")
    void ingestCapabilityIsDeclared() {
        ToolCapability capability = ToolCapability.forBuiltIn(KnowledgeBaseIngestTool.NAME);

        assertTrue(capability.declared());
        assertEquals(List.of("network", "read", "write"), capability.capabilities());
        assertEquals(ToolCapability.SideEffectType.FILE_WRITE, capability.sideEffectType());
        assertEquals(ToolCapability.NetworkBehavior.GUARDED, capability.networkBehavior());
    }

    @Test
    @DisplayName("knowledge_base_delete_document 已声明 read/delete/network + FILE_WRITE + GUARDED")
    void deleteCapabilityIsDeclared() {
        ToolCapability capability = ToolCapability.forBuiltIn(KnowledgeBaseDeleteDocumentTool.NAME);

        assertTrue(capability.declared());
        assertEquals(List.of("read", "delete", "network"), capability.capabilities());
        assertEquals(ToolCapability.SideEffectType.FILE_WRITE, capability.sideEffectType());
        assertEquals(ToolCapability.NetworkBehavior.GUARDED, capability.networkBehavior());
    }
}
