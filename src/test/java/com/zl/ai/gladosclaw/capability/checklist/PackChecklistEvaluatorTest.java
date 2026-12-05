package com.zl.ai.gladosclaw.capability.checklist;

import com.zl.ai.gladosclaw.capability.CapabilityPack;
import com.zl.ai.gladosclaw.capability.CapabilityPackScope;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.session.ExecutionEventRecord;
import com.zl.ai.gladosclaw.session.Session;
import com.zl.ai.gladosclaw.session.ToolCallRecord;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PackChecklistEvaluatorTest {

    private final PackChecklistEvaluator evaluator = new PackChecklistEvaluator();

    @Test
    void keepsResultsAndEvidenceMappedToTheirOwnPack() {
        CapabilityPackScope.Snapshot snapshot = snapshot(
                pack("alpha-pack", "报告"), pack("beta-pack", "测试已运行"));

        PackChecklistEvaluator.Result result = evaluator.evaluate(snapshot,
                new PackChecklistEvaluator.Input(
                        List.of(tool("write_file", "report.md", "written", true)), List.of(), List.of()));

        assertEquals(2, result.packs().size());
        assertEquals(PackChecklistEvaluator.EvidenceType.UNVERIFIED,
                result.pack("alpha-pack").items().get(0).type());
        assertEquals(PackChecklistEvaluator.EvidenceType.UNKNOWN,
                result.pack("beta-pack").items().get(0).type());
        assertTrue(result.pack("alpha-pack").items().get(0).evidence().stream()
                .anyMatch(entry -> entry.contains("write_file")));
        assertFalse(result.pack("beta-pack").items().get(0).evidence().stream()
                .anyMatch(entry -> entry.contains("write_file")));
    }

    @Test
    void successfulToolsAndAssistantClaimsNeverVerifyQualityItems() {
        CapabilityPackScope.Snapshot snapshot = snapshot(
                pack("quality-pack", "测试已运行", "通读修订并检查篇幅与语气"));
        PackChecklistEvaluator.Input input = new PackChecklistEvaluator.Input(
                List.of(tool("exec", "mvn test", "BUILD SUCCESS", true)), List.of(),
                List.of(new Message("assistant", "测试已通过，已完成整体质量验收。")));

        PackChecklistEvaluator.Result result = evaluator.evaluate(snapshot, input);

        assertEquals(PackChecklistEvaluator.EvidenceType.UNVERIFIED,
                result.pack("quality-pack").items().get(0).type());
        assertNotEquals(PackChecklistEvaluator.EvidenceType.VERIFIED,
                result.pack("quality-pack").items().get(1).type());
        assertFalse(result.pack("quality-pack").accepted());
    }

    @Test
    void pureAssistantCompletionClaimIsNotVerification() {
        PackChecklistEvaluator.Result result = evaluator.evaluate(
                snapshot(pack("claim-pack", "测试已运行")),
                new PackChecklistEvaluator.Input(null, null,
                        List.of(new Message("assistant", "所有测试已通过，completed。"))));

        assertEquals(PackChecklistEvaluator.EvidenceType.UNVERIFIED,
                result.pack("claim-pack").items().get(0).type());
        assertFalse(result.pack("claim-pack").accepted());
    }

    @Test
    void verifiedTokenCannotForgePassingEvidence() {
        PackChecklistEvaluator.Result result = evaluator.evaluate(
                snapshot(pack("token-pack", "通读修订")),
                new PackChecklistEvaluator.Input(null, null,
                        List.of(new Message("assistant", "[checklist:token-pack:0] VERIFIED 已验收"))));

        PackChecklistEvaluator.ItemEvidence item = result.pack("token-pack").items().get(0);
        assertEquals(PackChecklistEvaluator.EvidenceType.UNVERIFIED, item.type());
        assertTrue(item.evidence().stream().anyMatch(entry -> entry.contains("登记证据")));
        assertFalse(result.pack("token-pack").accepted());
    }

    @Test
    void missingEvidenceStaysUnknownAndReminderIdentifiesPackAndItem() {
        PackChecklistEvaluator.Result result = evaluator.evaluate(
                snapshot(pack("empty-pack", "联网核实来源")),
                new PackChecklistEvaluator.Input(null, null, null));

        PackChecklistEvaluator.ItemEvidence item = result.pack("empty-pack").items().get(0);
        assertEquals(PackChecklistEvaluator.EvidenceType.UNKNOWN, item.type());
        assertFalse(item.evidence().isEmpty());

        PackChecklistTracker tracker = new PackChecklistTracker();
        assertTrue(tracker.shouldRemind(result));
        String reminder = tracker.reminder(result);
        assertFalse(reminder.isBlank());
        assertTrue(reminder.contains("empty-pack"));
        assertTrue(reminder.contains("联网核实来源"));
    }

    @Test
    void evaluationIsStatelessBetweenTurns() {
        CapabilityPackScope.Snapshot snapshot = snapshot(pack("turn-pack", "测试已运行"));
        PackChecklistEvaluator.Input firstTurn = new PackChecklistEvaluator.Input(
                List.of(tool("exec", "npm test", "passed", true)), List.of(),
                List.of(new Message("assistant", "测试通过")));
        PackChecklistEvaluator.Input nextTurn = new PackChecklistEvaluator.Input(null, null, null);

        assertEquals(PackChecklistEvaluator.EvidenceType.UNVERIFIED,
                evaluator.evaluate(snapshot, firstTurn).pack("turn-pack").items().get(0).type());
        assertEquals(PackChecklistEvaluator.EvidenceType.UNKNOWN,
                evaluator.evaluate(snapshot, nextTurn).pack("turn-pack").items().get(0).type());
        assertEquals(PackChecklistEvaluator.EvidenceType.UNVERIFIED,
                evaluator.evaluate(snapshot, firstTurn).pack("turn-pack").items().get(0).type());
    }

    @Test
    void executionEventEvidenceIsTracedAndFailedToolDoesNotCount() {
        ExecutionEventRecord event = new ExecutionEventRecord("activity", 1, "web:test", "turn", 0,
                "tool", "end", "success", "read", "", "[checklist:trace-pack:0:verified]");
        PackChecklistEvaluator.Result result = evaluator.evaluate(
                snapshot(pack("trace-pack", "已报告步骤日志与最终结果")),
                new PackChecklistEvaluator.Input(
                        List.of(tool("write_file", "result.md", "permission denied", false)), List.of(event), List.of()));

        PackChecklistEvaluator.ItemEvidence item = result.pack("trace-pack").items().get(0);
        assertTrue(item.evidence().stream().anyMatch(entry -> entry.contains("登记证据")));
        assertEquals(PackChecklistEvaluator.EvidenceType.VERIFIED, item.type());
        assertFalse(item.evidence().stream().anyMatch(entry -> entry.contains("交付文件工具")));
    }

    @Test
    void inputCanBeBuiltFromSessionEvidence() {
        Session session = new Session("web:checklist-test");
        session.setToolCallRecords(List.of(tool("exec", "mvn test", "success", true)));
        session.addMessage("assistant", "已完成测试");

        PackChecklistEvaluator.Input input = PackChecklistEvaluator.Input.from(session);
        PackChecklistEvaluator.Result result = evaluator.evaluate(
                snapshot(pack("session-pack", "测试已运行")), input);

        assertEquals(1, input.toolRecords().size());
        assertEquals(1, input.messages().size());
        assertEquals(PackChecklistEvaluator.EvidenceType.UNVERIFIED,
                result.pack("session-pack").items().get(0).type());
    }

    private static ToolCallRecord tool(String name, String args, String result, boolean success) {
        return new ToolCallRecord(name, args, result, success, 0);
    }

    private static CapabilityPackScope.Snapshot snapshot(CapabilityPack.Loaded... packs) {
        return new CapabilityPackScope.Snapshot(
                java.util.Arrays.stream(packs)
                        .map(pack -> new CapabilityPackScope.Entry(pack, Path.of(".")))
                        .toList(), true);
    }

    private static CapabilityPack.Loaded pack(String id, String... checklist) {
        CapabilityPack manifest = new CapabilityPack();
        manifest.setId(id);
        manifest.setVersion("1.0.0");
        manifest.setName(id);
        manifest.setStatus("published");
        manifest.setChecklist(List.of(checklist));
        manifest.normalize();
        return new CapabilityPack.Loaded(manifest, CapabilityPack.Source.LOCAL,
                Path.of("."), "", "test-hash", List.of());
    }
}
