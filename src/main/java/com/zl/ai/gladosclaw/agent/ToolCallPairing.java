package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolCall;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 修复历史里 tool_calls 与 tool 结果的配对关系，使请求满足 OpenAI 兼容协议约束：
 *
 * <ol>
 *   <li>assistant(tool_calls) 里的每个 tool_call_id，后续必须紧跟对应的 tool 结果消息；</li>
 *   <li>每条 tool 消息都必须能对应到前面某条 assistant(tool_calls)。</li>
 * </ol>
 *
 * <p>历史可能只保留了一半配对，来源有几处：请求前的上下文预算裁剪
 * （{@link ContextBudgetPlanner} 按新到旧贪心保留，不知道消息分组）、
 * 会话截断、以及上一轮在工具执行途中被中断（进程重启、异常）——
 * 此时 assistant 消息已落盘、结果从未写回。把这样的历史发给网关会直接得到
 * 400 {@code "No tool output found for function call ..."}，
 * 且该会话后续每一轮都会失败。</p>
 *
 * <p>修复策略是"补齐"而不是"丢弃 tool_calls"：为缺失结果补一条明确的占位说明，
 * 既满足协议，也让模型知道这次调用发生过、只是输出不可用（不会误以为调用成功了）。</p>
 */
public final class ToolCallPairing {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.tool-pairing");

    /** 结果确实缺失时补的占位内容：不伪造工具输出，只如实说明。 */
    public static final String MISSING_RESULT_PLACEHOLDER =
            "（工具结果不可用：该次调用的输出已被上下文裁剪丢弃，或执行在结果写回前中断）";

    private ToolCallPairing() {
    }

    /**
     * 返回一份满足配对约束的消息列表；无需修复时按原顺序返回等价列表。
     *
     * @param history 待发送给模型的历史消息
     * @return 修复后的消息列表（不修改入参列表本身）
     */
    public static List<Message> repair(List<Message> history) {
        if (history == null || history.isEmpty()) {
            return history == null ? List.of() : history;
        }
        List<Message> repaired = new ArrayList<>(history.size());
        int droppedResults = 0;
        int addedPlaceholders = 0;
        int droppedIncompleteCalls = 0;

        int index = 0;
        while (index < history.size()) {
            Message message = history.get(index);
            if (message == null) {
                index++;
                continue;
            }
            String role = message.getRole() == null ? "" : message.getRole();
            if (!"assistant".equals(role) || message.getToolCalls() == null
                    || message.getToolCalls().isEmpty()) {
                if ("tool".equals(role)) {
                    // 找不到对应的 assistant(tool_calls)：历史开头的孤立结果，
                    // 或预算裁剪丢掉了发起方，保留它会让网关直接拒绝整段请求。
                    droppedResults++;
                } else {
                    repaired.add(message);
                }
                index++;
                continue;
            }

            repaired.add(message);
            Map<String, ToolCall> pending = new LinkedHashMap<>();
            List<ToolCall> usableCalls = new ArrayList<>();
            for (ToolCall call : message.getToolCalls()) {
                // 名称无法从历史可靠恢复；缺 ID 则仍可沿用 normalizeId 的本地配对修复。
                // 这里只修复历史，当前轮的残缺调用必须由解析器报错，不能静默过滤。
                if (call != null && call.getName() != null && !call.getName().isBlank()) {
                    usableCalls.add(call);
                    pending.put(normalizeId(call), call);
                } else {
                    droppedIncompleteCalls++;
                }
            }
            if (usableCalls.size() != message.getToolCalls().size()) {
                message.setToolCalls(usableCalls);
            }
            if (usableCalls.isEmpty()) {
                // 整条 assistant 消息只剩残片：若也没有正文，则该消息没有有效载荷。
                if (message.getContent() == null || message.getContent().isBlank()) {
                    repaired.remove(repaired.size() - 1);
                }
                index++;
                continue;
            }

            // 工具执行可能在历史中留下 user 图片消息或其他非 tool 消息。先暂存这些
            // 消息，直到本批所有 tool 结果收齐，再按协议顺序输出 tool 结果和暂存消息。
            Map<String, Message> results = new LinkedHashMap<>();
            List<Message> deferred = new ArrayList<>();
            int cursor = index + 1;
            while (cursor < history.size() && !pending.isEmpty()) {
                Message candidate = history.get(cursor);
                if (candidate == null) {
                    cursor++;
                    continue;
                }
                String candidateRole = candidate.getRole() == null ? "" : candidate.getRole();
                if ("assistant".equals(candidateRole)) break;
                if ("tool".equals(candidateRole)) {
                    String toolCallId = candidate.getToolCallId();
                    if (toolCallId != null && pending.remove(toolCallId) != null) {
                        results.put(toolCallId, candidate);
                    } else {
                        droppedResults++;
                    }
                } else {
                    deferred.add(candidate);
                }
                cursor++;
            }

            for (ToolCall call : message.getToolCalls()) {
                if (call == null) continue;
                String toolCallId = normalizeId(call);
                Message result = results.get(toolCallId);
                if (result != null) {
                    repaired.add(result);
                } else {
                    repaired.add(Message.tool(toolCallId, MISSING_RESULT_PLACEHOLDER));
                    addedPlaceholders++;
                }
            }
            repaired.addAll(deferred);
            index = cursor;
        }

        if (droppedResults > 0 || addedPlaceholders > 0 || droppedIncompleteCalls > 0) {
            logger.warn("Repaired unpaired tool calls before provider request", Map.of(
                    "dropped_results", droppedResults,
                    "added_placeholders", addedPlaceholders,
                    "dropped_incomplete_calls", droppedIncompleteCalls));
        }
        return repaired;
    }

    /**
     * 工具调用必须带 id 才能被结果配对；历史里没有 id 的调用（非标准网关返回）
     * 补一个稳定 id，避免整段请求因无法配对而被拒。
     */
    private static String normalizeId(ToolCall call) {
        String id = call.getId();
        if (id != null && !id.isBlank()) return id;
        String generated = "call_" + UUID.randomUUID();
        call.setId(generated);
        return generated;
    }
}
