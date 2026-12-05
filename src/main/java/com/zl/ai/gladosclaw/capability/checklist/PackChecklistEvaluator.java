package com.zl.ai.gladosclaw.capability.checklist;

import com.zl.ai.gladosclaw.capability.CapabilityPack;
import com.zl.ai.gladosclaw.capability.CapabilityPackScope;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.session.ExecutionEventRecord;
import com.zl.ai.gladosclaw.session.Session;
import com.zl.ai.gladosclaw.session.ToolCallRecord;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Rule-based, explainable checklist evidence projection for one turn.
 *
 * <p>This class never executes a pack hook or treats an assistant's completion claim as
 * verification. Weak evidence remains {@link EvidenceType#UNVERIFIED}; evidence which is
 * not applicable or cannot be observed remains {@link EvidenceType#UNKNOWN}.</p>
 */
public final class PackChecklistEvaluator {
    private static final int MAX_EVIDENCE = 6;
    private static final int EXCERPT = 240;
    private static final Pattern CHECKLIST_TOKEN = Pattern.compile(
            "(?i)\\[\\s*checklist\\s*:\\s*([a-z0-9-]{2,32})\\s*:\\s*(\\d+)"
                    + "(?:\\s*:\\s*(verified|unverified|unknown))?\\s*\\]");
    private static final Pattern CLAIM = Pattern.compile(
            "(?i)(已(完成|确认|检查|核对|验收|测试|运行)|通过|success|passed|verified|completed)");
    private static final Set<String> EXEC = Set.of("exec", "run_command", "shell");
    private static final Set<String> VIEW = Set.of("view_image");
    private static final Set<String> READ = Set.of("read_file", "open_file");
    private static final Set<String> ASK = Set.of("ask_user");
    private static final Set<String> WRITE = Set.of("write_file", "edit_file", "create_file");
    private static final Set<String> SEARCH = Set.of("web_search", "web_fetch", "knowledge_base_search");

    /** Inputs should already be limited to the current turn by the caller. */
    public record Input(List<ToolCallRecord> toolRecords, List<ExecutionEventRecord> executionEvents,
                        List<Message> messages) {
        public Input {
            toolRecords = toolRecords == null ? List.of() : List.copyOf(toolRecords);
            executionEvents = executionEvents == null ? List.of() : List.copyOf(executionEvents);
            messages = messages == null ? List.of() : List.copyOf(messages);
        }

        public static Input from(Session session) {
            if (session == null) throw new IllegalArgumentException("session must not be null");
            return new Input(session.getToolCallRecords(), session.getExecutionEvents(), session.getMessages());
        }
    }

    public enum EvidenceType { VERIFIED, UNVERIFIED, UNKNOWN }

    /** An evidence token may be placed in a tool result, execution event or assistant message. */
    public record ChecklistEvidence(String packId, int itemIndex, EvidenceType type, String detail) {
        public ChecklistEvidence {
            if (!isPackId(packId)) throw new IllegalArgumentException("invalid pack id");
            if (itemIndex < 0) throw new IllegalArgumentException("itemIndex must be zero-based and non-negative");
            if (type == null) type = EvidenceType.UNVERIFIED;
            detail = bounded(detail, EXCERPT);
        }
    }

    public record ItemEvidence(int index, String item, EvidenceType type, List<String> evidence) {
        public ItemEvidence {
            item = item == null ? "" : item;
            evidence = evidence == null ? List.of() : List.copyOf(evidence);
        }
    }

    public record PackResult(String packId, List<ItemEvidence> items) {
        public PackResult {
            items = items == null ? List.of() : List.copyOf(items);
        }
        public boolean accepted() {
            return !items.isEmpty() && items.stream().allMatch(item -> item.type() == EvidenceType.VERIFIED);
        }
    }

    public record Result(Map<String, PackResult> packs) {
        public Result {
            packs = packs == null ? Map.of() : Map.copyOf(packs);
        }
        public PackResult pack(String packId) { return packs.get(packId); }
    }

    public Result evaluate(CapabilityPackScope.Snapshot snapshot, Input input) {
        if (snapshot == null) throw new IllegalArgumentException("snapshot must not be null");
        if (input == null) input = new Input(null, null, null);
        Trace trace = new Trace(input);
        Map<String, PackResult> results = new LinkedHashMap<>();
        for (var entry : snapshot.packs()) {
            CapabilityPack.Loaded loaded = entry.pack();
            String id = loaded.manifest().getId();
            List<ItemEvidence> items = new ArrayList<>();
            List<String> checklist = loaded.manifest().getChecklist();
            for (int i = 0; i < checklist.size(); i++) {
                items.add(evaluateItem(loaded, i, checklist.get(i), trace));
            }
            results.put(id, new PackResult(id, items));
        }
        return new Result(results);
    }

    private ItemEvidence evaluateItem(CapabilityPack.Loaded loaded, int index, String item, Trace trace) {
        String id = loaded.manifest().getId();
        List<String> evidence = new ArrayList<>();
        EvidenceType best = EvidenceType.UNKNOWN;
        for (ChecklistEvidence token : trace.tokens) {
            if (!id.equals(token.packId()) || index != token.itemIndex()) continue;
            evidence.add("登记证据: " + token.detail());
            if (token.type() == EvidenceType.UNVERIFIED) best = EvidenceType.UNVERIFIED;
            else if (token.type() == EvidenceType.VERIFIED && best != EvidenceType.UNVERIFIED) {
                best = EvidenceType.VERIFIED;
            }
        }
        // A token only provides evidence for this item; built-in quality rules are not
        // weakened by another rule's weak tool trace. UNKNOWN markers never auto-pass.
        EvidenceType rule = ruleFor(loaded, item, trace, evidence);
        if (best == EvidenceType.UNKNOWN) best = rule;
        else if (rule == EvidenceType.UNVERIFIED) best = EvidenceType.UNVERIFIED;
        if (evidence.isEmpty()) evidence.add("本轮没有可核对的工具、事件或交付证据");
        return new ItemEvidence(index, item, best, evidence);
    }

    private EvidenceType ruleFor(CapabilityPack.Loaded loaded, String item, Trace trace, List<String> evidence) {
        String text = item.toLowerCase(Locale.ROOT);
        String id = loaded.manifest().getId();
        boolean visual = contains(text, "截图", "view_image", "目检", "关键帧", "渲染预览", "最终图片已用");
        boolean verifyRead = contains(text, "重新打开", "重新读取", "重新核对", "单元格生成后");
        boolean execution = contains(text, "构建", "测试", "lint", "用例已运行", "网格检查");
        boolean approval = contains(text, "确认流程", "已用 ask_user", "预算已确认", "不可逆操作");
        boolean sources = contains(text, "来源", "联网核实", "知识库引用");
        boolean deliverable = contains(text, "交付", "产出", "输出三个", "改动文件清单", "步骤日志", "报告");
        boolean process = contains(text, "通读修订", "篇幅", "语气", "只涉及", "隔离", "不稳定用例", "连续性", "未重复提交");

        if (visual) {
            List<ToolCallRecord> views = trace.successful(VIEW);
            if (views.isEmpty()) return trace.claim(evidence, "目检/视觉验收声明", EvidenceType.UNKNOWN);
            evidence.addAll(trace.describe(views, "视觉检查工具"));
            // view_image only proves that an image was inspected, never that it met every criterion.
            return EvidenceType.UNVERIFIED;
        }
        if (execution) {
            List<ToolCallRecord> runs = trace.successful(EXEC).stream()
                    .filter(call -> contains((call.getArgsSummary() + " " + call.getResultSummary()).toLowerCase(Locale.ROOT),
                            "test", "build", "lint", "mvn", "gradle", "npm", "pytest", "测试", "构建", "网格", "mesh", "非流形", "manifold"))
                    .toList();
            if (runs.isEmpty()) return trace.claim(evidence, "运行/检查声明", EvidenceType.UNKNOWN);
            evidence.addAll(trace.describe(runs, "执行记录"));
            return EvidenceType.UNVERIFIED;
        }
        if (approval) {
            List<ToolCallRecord> approvals = trace.successful(ASK);
            if (approvals.isEmpty()) return trace.claim(evidence, "确认声明", EvidenceType.UNKNOWN);
            evidence.addAll(trace.describe(approvals, "用户确认工具"));
            return EvidenceType.UNVERIFIED;
        }
        if (sources) {
            List<ToolCallRecord> found = trace.successful(SEARCH);
            if (found.isEmpty()) return trace.claim(evidence, "来源声明", EvidenceType.UNKNOWN);
            evidence.addAll(trace.describe(found, "检索/引用工具"));
            return EvidenceType.UNVERIFIED;
        }
        if (verifyRead) {
            List<ToolCallRecord> writes = trace.successful(WRITE);
            List<ToolCallRecord> reads = trace.successful(READ);
            if (writes.isEmpty() || reads.isEmpty()) {
                return trace.claim(evidence, "回读声明", EvidenceType.UNKNOWN);
            }
            evidence.addAll(trace.describe(writes, "生成记录"));
            evidence.addAll(trace.describe(reads, "回读记录"));
            return EvidenceType.UNVERIFIED;
        }
        if (deliverable) {
            List<ToolCallRecord> writes = trace.successful(WRITE);
            if (!writes.isEmpty()) {
                evidence.addAll(trace.describe(writes, "交付文件工具"));
                evidence.add("工具结果只证明文件操作成功，不能证明清单内容完整");
                return EvidenceType.UNVERIFIED;
            }
            if (trace.hasAssistantDelivery()) {
                evidence.add("本轮 assistant 消息包含交付说明；纯文本交付仍需用户或独立复核");
                return EvidenceType.UNVERIFIED;
            }
            return EvidenceType.UNKNOWN;
        }
        if (process) {
            trace.claim(evidence, "质量/流程声明", EvidenceType.UNKNOWN);
            evidence.add("该类整体质量或流程要求不能由工具名称自动验收");
            return EvidenceType.UNKNOWN;
        }
        // Custom local packs get the same conservative generic core. Required tools are
        // hints only; a successful tool call is not a blanket pass for arbitrary criteria.
        if (!loaded.manifest().getRequires().getTools().isEmpty()) {
            evidence.add("包声明工具仅作提示，不作为本项完成证明");
        }
        return EvidenceType.UNKNOWN;
    }

    private static boolean contains(String value, String... needles) {
        for (String needle : needles) if (value.contains(needle)) return true;
        return false;
    }

    private static boolean isPackId(String value) {
        return value != null && value.matches("[a-z0-9-]{2,32}")
                && !value.startsWith("-") && !value.endsWith("-");
    }

    private static String bounded(String value, int max) {
        if (value == null) return "";
        String clean = value.replaceAll("[\\p{Cntrl}&&[^\\r\\n\\t]]", "").trim();
        return clean.length() <= max ? clean : clean.substring(0, max) + "…";
    }

    private static final class Trace {
        private final List<ToolCallRecord> records = new ArrayList<>();
        private final List<Message> messages;
        private final List<ChecklistEvidence> tokens = new ArrayList<>();

        private Trace(Input input) {
            this.messages = input.messages();
            for (ToolCallRecord record : input.toolRecords()) if (record != null) records.add(record);
            // Events supply trace and token evidence; tool success remains authoritative
            // for tool execution so a duplicate event cannot inflate the evidence count.
            for (ExecutionEventRecord event : input.executionEvents()) {
                if (event == null) continue;
                scanTokens(event.getLabel(), event.getStatus(), event.getArgsSummary(), event.getResultSummary());
            }
            for (ToolCallRecord record : input.toolRecords()) {
                if (record != null) scanTokens(record.getToolName(), record.getResultSummary(), record.getArgsSummary());
            }
            for (Message message : messages) {
                if (message != null) scanTokens(message.getRole(), message.getContent());
            }
        }

        private List<ToolCallRecord> successful(Set<String> names) {
            return records.stream().filter(r -> r.isSuccess()
                    && r.getToolName() != null && names.contains(r.getToolName().toLowerCase(Locale.ROOT))).toList();
        }

        private List<String> describe(List<ToolCallRecord> calls, String prefix) {
            List<String> descriptions = new ArrayList<>();
            calls.stream().limit(MAX_EVIDENCE).forEach(call -> descriptions.add(prefix + ": "
                    + call.getToolName() + " 参数=" + bounded(call.getArgsSummary(), 120)
                    + " 结果=" + bounded(call.getResultSummary(), 160)));
            return descriptions;
        }

        private EvidenceType claim(List<String> evidence, String kind, EvidenceType fallback) {
            for (Message message : messages) {
                if (message == null || !"assistant".equals(message.getRole())) continue;
                String content = message.getContent();
                if (content != null && CLAIM.matcher(content).find()) {
                    evidence.add(kind + ": " + bounded(content, EXCERPT));
                    return EvidenceType.UNVERIFIED;
                }
            }
            return fallback;
        }

        private boolean hasAssistantDelivery() {
            return messages.stream().filter(m -> m != null && "assistant".equals(m.getRole()))
                    .map(Message::getContent).anyMatch(c -> c != null && !c.isBlank());
        }

        private void scanTokens(String... values) {
            for (String value : values) {
                if (value == null) continue;
                var matcher = CHECKLIST_TOKEN.matcher(value);
                while (matcher.find()) {
                    String id = matcher.group(1);
                    int index = Integer.parseInt(matcher.group(2));
                    EvidenceType type = matcher.group(3) == null ? EvidenceType.UNVERIFIED
                            : EvidenceType.valueOf(matcher.group(3).toUpperCase(Locale.ROOT));
                    // The registration API may carry trusted structured evidence; an
                    // untyped text token remains UNVERIFIED and cannot auto-pass an item.
                    tokens.add(new ChecklistEvidence(id, index, type, bounded(value, EXCERPT)));
                }
            }
        }
    }
}
