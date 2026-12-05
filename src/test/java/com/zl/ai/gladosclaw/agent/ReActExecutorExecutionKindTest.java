package com.zl.ai.gladosclaw.agent;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import com.zl.ai.gladosclaw.providers.ToolCall;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 主对话执行过程统一收纳：工具名 → 事件分类与容器型调用判定的确定性规则。
 */
class ReActExecutorExecutionKindTest {

    @Test
    void classifiesSkillToolAsSkillActivity() {
        assertEquals("skill", ReActExecutor.executionKindForTool("skills"));
        assertEquals("tool", ReActExecutor.executionKindForTool("read_file"));
        assertEquals("tool", ReActExecutor.executionKindForTool(null));
    }

    @Test
    void classifiesTokenUsageBySessionAndToolFollowup() {
        assertEquals("conversation", ReActExecutor.usageSource(null));
        assertEquals("conversation", ReActExecutor.usageSource("web:session-1"));
        assertEquals("channel", ReActExecutor.usageSource("dingtalk:chat-1"));
        assertEquals("heartbeat", ReActExecutor.usageSource("heartbeat:default"));
        assertEquals("subagent", ReActExecutor.usageSource("subagent:task-1"));

        ToolCall skill = new ToolCall("skill-1", "skills", Map.of("action", "invoke"));
        ToolCall tool = new ToolCall("tool-1", "read_file", Map.of("path", "README.md"));
        assertEquals("skill", ReActExecutor.usageSourceAfterTools("conversation", List.of(skill)));
        assertEquals("tool", ReActExecutor.usageSourceAfterTools("conversation", List.of(tool)));
        assertEquals("conversation", ReActExecutor.usageSourceAfterTools("conversation", List.of()));
    }

    @Test
    void spawnAndCollaborateAreContainerTools() {
        assertTrue(ReActExecutor.isContainerTool("spawn"));
        assertTrue(ReActExecutor.isContainerTool("collaborate"));
        assertFalse(ReActExecutor.isContainerTool("skills"));
        assertFalse(ReActExecutor.isContainerTool("bash"));
    }

    @Test
    void backgroundSpawnResultIsDetectedWithoutFailingOnPlainText() {
        String background = "{\"taskId\":\"task-1\",\"label\":\"核对实现\",\"effectiveMode\":\"background\"}";
        String sync = "{\"taskId\":\"task-2\",\"label\":\"核对实现\",\"effectiveMode\":\"sync\"}";

        assertTrue(ReActExecutor.isBackgroundSpawnResult(background));
        assertFalse(ReActExecutor.isBackgroundSpawnResult(sync));
        assertFalse(ReActExecutor.isBackgroundSpawnResult("同步子代理已完成：结果摘要"));
        assertFalse(ReActExecutor.isBackgroundSpawnResult(null));

        assertEquals("核对实现", ReActExecutor.backgroundSpawnLabel(background));
        assertEquals("task-1", ReActExecutor.backgroundSpawnTaskId(background));
        // 非 JSON 结果不抛异常，回退为随机 id
        String fallbackId = ReActExecutor.backgroundSpawnTaskId("plain text");
        assertTrue(fallbackId != null && !fallbackId.isBlank());
    }
}
