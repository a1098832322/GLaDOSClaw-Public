package com.zl.ai.gladosclaw.session;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 执行事件投影契约测试（ARC-03）。
 *
 * <p>覆盖三件事：投影自带版本号、{@code rootExecutionId} 的语义（不是
 * {@code /api/turns/current} 的 turnId）、以及会话层按 {@code eventId} 去重与
 * sequence 单调分配——这三条是"实时与历史能对上同一份事件"的前提。</p>
 *
 * <h2>运行方式</h2>
 * <pre>mvn test -Dtest=ExecutionEventRecordContractTest</pre>
 */
@DisplayName("执行事件投影契约测试")
class ExecutionEventRecordContractTest {

    private static ExecutionEventRecord event(String activityId, String rootExecutionId) {
        return new ExecutionEventRecord(activityId, 0L, "web:s1", rootExecutionId, -1,
                "tool", "start", "RUNNING", "read_file", "path=/tmp/a", "");
    }

    // ------------------------------------------------------------------
    // 版本号
    // ------------------------------------------------------------------

    @Test
    @DisplayName("新建投影自带 schemaVersion，不需要调用方显式设置")
    void schemaVersionDefaultsToCurrentContract() {
        assertEquals(ExecutionEventRecord.SCHEMA_VERSION, event("a", "root-1").getSchemaVersion());
        assertEquals("1", ExecutionEventRecord.SCHEMA_VERSION);
    }

    @Test
    @DisplayName("每个投影自带 eventId，两条事件不会撞号")
    void eventIdIsUniquePerRecord() {
        assertNotEquals(event("a", "root-1").getEventId(), event("b", "root-1").getEventId());
        assertFalse(event("a", "root-1").getEventId().isBlank());
    }

    // ------------------------------------------------------------------
    // rootExecutionId 语义
    // ------------------------------------------------------------------

    @Test
    @DisplayName("rootExecutionId 原样保留执行根 ID（不是 turnId）")
    void rootExecutionIdHoldsTheExecutionRoot() {
        ExecutionEventRecord record = event("tool-1", "exec-root-42");

        assertEquals("exec-root-42", record.getRootExecutionId());
        record.setRootExecutionId("exec-root-43");
        assertEquals("exec-root-43", record.getRootExecutionId());
    }

    @Test
    @DisplayName("rootExecutionId 与 activityId 是两个槽位，不得互相覆盖")
    void rootExecutionIdIsDistinctFromActivityId() {
        ExecutionEventRecord record = event("tool-1", "exec-root-42");

        assertEquals("tool-1", record.getActivityId());
        assertEquals("exec-root-42", record.getRootExecutionId());
    }

    @Test
    @DisplayName("历史 turnId 可以迁移到 rootExecutionId，写出时不再生成旧字段")
    void legacyTurnIdIsReadAsRootExecutionId() throws Exception {
        ObjectMapper mapper = new ObjectMapper();

        ExecutionEventRecord restored = mapper.readValue(
                "{\"turnId\":\"legacy-root-42\"}", ExecutionEventRecord.class);

        assertEquals("legacy-root-42", restored.getRootExecutionId());
        assertFalse(mapper.writeValueAsString(restored).contains("\"turnId\""));
    }

    // ------------------------------------------------------------------
    // 会话层去重与序号
    // ------------------------------------------------------------------

    @Test
    @DisplayName("同一 eventId 重放被丢弃，不产生重复事件")
    void replayWithSameEventIdIsDropped() {
        Session session = new Session("web:s1");
        ExecutionEventRecord first = event("tool-1", "root-1");
        ExecutionEventRecord replay = event("tool-1", "root-1");
        replay.setEventId(first.getEventId());

        session.addExecutionEvent(first);
        session.addExecutionEvent(replay);

        assertEquals(1, session.getExecutionEvents().size());
    }

    @Test
    @DisplayName("重放事件不推进 sequence（否则历史里会出现序号空洞）")
    void replayDoesNotAdvanceSequence() {
        Session session = new Session("web:s1");
        ExecutionEventRecord first = event("tool-1", "root-1");
        ExecutionEventRecord replay = event("tool-1", "root-1");
        replay.setEventId(first.getEventId());

        session.addExecutionEvent(first);
        session.addExecutionEvent(replay);
        ExecutionEventRecord next = event("tool-2", "root-1");
        session.addExecutionEvent(next);

        assertEquals(1, session.getExecutionEvents().get(0).getSequence());
        assertEquals(2, next.getSequence(), "被丢弃的重放不该占掉一个序号");
    }

    @Test
    @DisplayName("sequence 按到达顺序单调递增，且显式给定的序号被尊重")
    void sequencesAreMonotonic() {
        Session session = new Session("web:s1");
        for (int i = 0; i < 5; i++) {
            session.addExecutionEvent(event("tool-" + i, "root-1"));
        }
        ExecutionEventRecord pinned = event("tool-pinned", "root-1");
        pinned.setSequence(100L);
        session.addExecutionEvent(pinned);
        session.addExecutionEvent(event("tool-after", "root-1"));

        long previous = 0L;
        for (ExecutionEventRecord record : session.getExecutionEvents()) {
            assertTrue(record.getSequence() > previous, "sequence 必须严格递增：" + record.getSequence());
            previous = record.getSequence();
        }
        assertEquals(100L, pinned.getSequence());
        assertEquals(101L, session.getExecutionEvents().get(6).getSequence());
    }

    @Test
    @DisplayName("空事件被忽略，不会污染序号")
    void nullEventIsIgnored() {
        Session session = new Session("web:s1");

        session.addExecutionEvent(null);
        session.addExecutionEvent(event("tool-1", "root-1"));

        assertEquals(1, session.getExecutionEvents().size());
        assertEquals(1, session.getExecutionEvents().get(0).getSequence());
    }

    @Test
    @DisplayName("messageIndex 有效时补 messageId，越界时不伪造")
    void messageIdIsResolvedOnlyWhenIndexIsValid() {
        Session session = new Session("web:s1");
        session.addFullMessage(com.zl.ai.gladosclaw.providers.Message.assistant("answer"));

        ExecutionEventRecord inRange = new ExecutionEventRecord("a", 0L, "web:s1", "root-1", 0,
                "tool", "start", "RUNNING", "read", "", "");
        ExecutionEventRecord outOfRange = new ExecutionEventRecord("b", 0L, "web:s1", "root-1", 9,
                "tool", "start", "RUNNING", "read", "", "");
        session.addExecutionEvent(inRange);
        session.addExecutionEvent(outOfRange);

        assertFalse(inRange.getMessageId() == null || inRange.getMessageId().isBlank());
        assertTrue(outOfRange.getMessageId() == null || outOfRange.getMessageId().isBlank());
    }
}
