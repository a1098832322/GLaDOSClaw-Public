package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.providers.Message;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 续写结果合并（需求 §7.5/§10.5）：同一消息延续、状态收敛、绝不产生第二条消息。
 */
@DisplayName("续写结果合并")
class ContinuationMergeTest {

    private static Message partial(String content) {
        Message message = new Message("assistant", content);
        message.setStreamStatus(Message.STREAM_STATUS_PARTIAL_INTERRUPTED);
        message.setStreamInterruptReason("INCOMPLETE");
        message.setContinuationAttempt(0);
        return message;
    }

    @Test
    @DisplayName("续写追加到原消息并回到 completed，续写次数递增")
    void appendsAndCompletesSameMessage() {
        Message target = partial("已生成的前半段。");
        String idBefore = target.getMessageId();

        ContinuationMerge.Result result = ContinuationMerge.apply(target,
                "后半段内容。", "思考过程", ReActExecutor::contentHash);

        assertEquals(idBefore, target.getMessageId(), "必须还是同一条消息");
        assertEquals("已生成的前半段。后半段内容。", target.getContent());
        assertEquals(Message.STREAM_STATUS_COMPLETED, target.getStreamStatus());
        assertNull(target.getStreamInterruptReason(), "完成后必须清掉中断原因");
        assertEquals(1, target.getContinuationAttempt());
        assertEquals("思考过程", target.getThinkingContent());
        assertFalse(result.dedupApplied());
        assertEquals(target.getContent().length(), result.contentLength());
        assertFalse(target.getStreamContentHash().isBlank(), "完成后必须重算内容哈希");
    }

    @Test
    @DisplayName("重复前文时去重后合并，且续写次数可累加")
    void dedupesBeforeMerging() {
        Message target = partial("开头。结尾部分是这样继续");
        ContinuationMerge.apply(target, "结尾部分是这样继续写的内容。", null, ReActExecutor::contentHash);
        assertEquals("开头。结尾部分是这样继续写的内容。", target.getContent());

        // 第二次续写：状态被重置为中断后可再次继续
        target.setStreamStatus(Message.STREAM_STATUS_PARTIAL_INTERRUPTED);
        ContinuationMerge.Result second = ContinuationMerge.apply(target,
                "又接着写了一点。", null, ReActExecutor::contentHash);
        assertEquals(2, second.attempt());
        assertEquals("开头。结尾部分是这样继续写的内容。又接着写了一点。", target.getContent());
    }

    @Test
    @DisplayName("思考内容按顺序累加，不覆盖已有思考")
    void appendsThinking() {
        Message target = partial("正文");
        target.setThinkingContent("第一段思考");
        ContinuationMerge.apply(target, "续写", "第二段思考", ReActExecutor::contentHash);
        assertEquals("第一段思考第二段思考", target.getThinkingContent());
    }

    @Test
    @DisplayName("空续写不改变正文，但仍收敛为完成态")
    void emptyContinuationKeepsContent() {
        Message target = partial("原文");
        ContinuationMerge.apply(target, "", null, ReActExecutor::contentHash);
        assertEquals("原文", target.getContent());
        assertEquals(Message.STREAM_STATUS_COMPLETED, target.getStreamStatus());
    }

    @Test
    @DisplayName("部分消息未被覆盖时哈希可用于继续前的校验")
    void contentHashIsStableAndContentDerived() {
        String hashA = ReActExecutor.contentHash("内容甲");
        assertEquals(hashA, ReActExecutor.contentHash("内容甲"));
        assertNotEquals(hashA, ReActExecutor.contentHash("内容乙"));
        assertEquals("", ReActExecutor.contentHash(""));
    }
}
