package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.agent.UserQuestionService;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import lombok.RequiredArgsConstructor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 问询工具（ask_user）：让 Agent 在计划或执行过程中向用户提问，并阻塞等待选择。
 *
 * <p>解决的问题：Agent 拿不准需求时只能"猜一个继续做"或者"停下来把问题写进回复"。
 * 前者容易白干，后者要么被忽略、要么还得再等一轮。本工具把问题变成一次结构化问询：
 * 用户在 CLI 终端或 Web 弹窗里点选，结果作为工具结果回到 Agent，它就能带着确定的答案继续。</p>
 *
 * <h2>一次问多题</h2>
 * <p>一次最多 {@value UserQuestionService#MAX_QUESTIONS} 道题，每题 2~{@value UserQuestionService#MAX_OPTIONS}
 * 个选项，可标 {@code multiSelect} 允许多选。Web 弹窗会逐题展示并显示当前进度，避免一次出现多个问题。</p>
 *
 * <h2>阻塞与失败</h2>
 * <p>工具会阻塞当前 Agent 直到用户作答、5 分钟超时或本轮执行被取消。
 * 用户关闭弹窗也会取消当前执行；这些情况返回"用户未作答"，绝不伪造用户没有做出的选择。</p>
 */
@RequiredArgsConstructor
public class AskUserTool implements Tool, SessionAware, ExecutionContextAware {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.tool");

    private final UserQuestionService questions;

    private final ThreadLocal<String> sessionKey = new ThreadLocal<>();
    private final ThreadLocal<AgentExecutionContext> executionContext = new ThreadLocal<>();

    @Override
    public String name() {
        return "ask_user";
    }

    @Override
    public String description() {
        return "当你需要用户做选择、确认方向或补充信息才能继续时，用本工具向用户提问并等待作答。"
                + "适用于：需求有歧义必须确认、多个实现方案需要用户拍板、要动有风险的操作前需要明确授权、"
                + "缺少只有用户才知道的信息。"
                + "不要用它问「你还要我做什么」这类空泛问题，也不要用它替代正常回答——"
                + "能从代码或已有上下文推断出来的事情自己决定，只在确实卡住时才问。\n"
                + "每题都必须显式判断单选还是多选，不要一律沿用默认的单选："
                + "只有当选项互斥、最终只能落一个时（二选一、方案取舍、是非确认）才用单选；"
                + "凡是用户可以同时要多项的问题——「要哪些 / 需要包含哪些 / 支持哪几种 / "
                + "同时满足哪几个条件 / 选择所有适用的」——都要设 multiSelect=true，"
                + "此时界面渲染成复选框，用户可以勾选多个。"
                + "判断标准很简单：用户同时选中两个选项是否合理？合理就该用多选。\n"
                + "一次最多 " + UserQuestionService.MAX_QUESTIONS + " 道题，每题 "
                + UserQuestionService.MIN_OPTIONS + "~" + UserQuestionService.MAX_OPTIONS
                + " 个选项，可设置 multiSelect 允许多选。";
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> optionSchema = new LinkedHashMap<>();
        optionSchema.put("type", "object");
        optionSchema.put("properties", Map.of(
                "label", Map.of("type", "string", "description", "选项文本（用户看到并选择的文字）"),
                "description", Map.of("type", "string",
                        "description", "该选项的含义、代价或适用场景，帮助用户判断（可选）")));
        optionSchema.put("required", List.of("label"));

        Map<String, Object> questionSchema = new LinkedHashMap<>();
        questionSchema.put("type", "object");
        questionSchema.put("properties", Map.of(
                "header", Map.of("type", "string",
                        "description", "极短标签（建议不超过 12 字），用于在弹窗里区分多道题"),
                "question", Map.of("type", "string",
                        "description", "完整问题。若这道题的答案可以有多个（用户可能同时要多项），"
                                + "记得同时把 multiSelect 设为 true，不要默认单选"),
                "multiSelect", Map.of("type", "boolean",
                        "description", "该题是否允许多选：用户可以同时勾选多个选项时设 true（界面渲染为复选框）；"
                                + "选项互斥、最终只能选一个时设 false（单选）。"
                                + "请按题目性质判断，不要一律用 false"),
                "options", Map.of("type", "array",
                        "description", "候选选项，至少 " + UserQuestionService.MIN_OPTIONS
                                + " 个、最多 " + UserQuestionService.MAX_OPTIONS + " 个",
                        "items", optionSchema)));
        questionSchema.put("required", List.of("question", "options"));

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("questions", Map.of("type", "array",
                "description", "要问的题目，最多 " + UserQuestionService.MAX_QUESTIONS + " 道",
                "items", questionSchema));
        properties.put("context", Map.of("type", "string",
                "description", "为什么需要问这一轮（可选），会展示给用户帮助他理解背景"));

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");
        params.put("properties", properties);
        params.put("required", List.of("questions"));
        return params;
    }

    @Override
    public String execute(Map<String, Object> args) {
        List<UserQuestionService.Question> parsed;
        try {
            parsed = parseQuestions(args.get("questions"));
        } catch (IllegalArgumentException e) {
            return "错误: " + e.getMessage();
        }
        if (parsed.isEmpty()) {
            return "错误: 请至少提供一道题（questions 不能为空）。如果你只是想说明情况，请直接写在回复里。";
        }

        String askingSession = sessionKey.get();
        AgentExecutionContext context = executionContext.get();
        String teamId = teamIdOf(askingSession);

        List<UserQuestionService.Answer> answers = questions.ask(
                askingSession, null, teamId, null, parsed,
                context == null ? null : context.cancellationToken());

        if (answers.isEmpty()) {
            logger.info("ask_user got no answer", Map.of(
                    "sessionKey", String.valueOf(askingSession),
                    "count", String.valueOf(parsed.size())));
            return "用户未作答（超时、关闭了弹窗，或本轮执行已被取消）。\n"
                    + "请不要替用户假设答案：要么基于已有信息给出可回退的默认方案并明确说明这是你的假设，"
                    + "要么停下来告诉用户你需要他的确认。";
        }
        return format(parsed, answers);
    }

    /** 把模型给的 JSON 结构解析成题目，并做边界校验。 */
    private static List<UserQuestionService.Question> parseQuestions(Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        if (list.size() > UserQuestionService.MAX_QUESTIONS) {
            throw new IllegalArgumentException("一次最多问 " + UserQuestionService.MAX_QUESTIONS
                    + " 道题，收到 " + list.size() + " 道。请拆成多轮，或合并最相关的几道。");
        }
        List<UserQuestionService.Question> result = new ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            if (!(list.get(i) instanceof Map<?, ?> map)) {
                throw new IllegalArgumentException("第 " + (i + 1) + " 道题格式不对，应为对象。");
            }
            String text = asText(map.get("question"));
            if (text.isBlank()) {
                throw new IllegalArgumentException("第 " + (i + 1) + " 道题缺少 question。");
            }
            List<UserQuestionService.Option> options = parseOptions(map.get("options"), i);
            result.add(new UserQuestionService.Question(
                    asText(map.get("header")),
                    text,
                    asBoolean(map.get("multiSelect")),
                    options));
        }
        return result;
    }

    private static List<UserQuestionService.Option> parseOptions(Object raw, int index) {
        if (!(raw instanceof List<?> list)) {
            throw new IllegalArgumentException("第 " + (index + 1) + " 道题缺少 options。");
        }
        if (list.size() < UserQuestionService.MIN_OPTIONS) {
            throw new IllegalArgumentException("第 " + (index + 1) + " 道题至少要有 "
                    + UserQuestionService.MIN_OPTIONS + " 个选项；如果只有一个合理答案，"
                    + "说明这不该用 ask_user 问，直接说明理由继续即可。");
        }
        if (list.size() > UserQuestionService.MAX_OPTIONS) {
            throw new IllegalArgumentException("第 " + (index + 1) + " 道题最多 "
                    + UserQuestionService.MAX_OPTIONS + " 个选项，收到 " + list.size() + " 个。");
        }
        List<UserQuestionService.Option> options = new ArrayList<>(list.size());
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                throw new IllegalArgumentException("第 " + (index + 1) + " 道题的选项格式不对，应为对象。");
            }
            String label = asText(map.get("label"));
            if (label.isBlank()) {
                throw new IllegalArgumentException("第 " + (index + 1) + " 道题有选项缺少 label。");
            }
            options.add(new UserQuestionService.Option(label, asText(map.get("description"))));
        }
        return options;
    }

    /** 把作答渲染成模型易读的文本。 */
    private static String format(List<UserQuestionService.Question> questions,
                                 List<UserQuestionService.Answer> answers) {
        StringBuilder sb = new StringBuilder("用户已回答：\n");
        for (int i = 0; i < questions.size(); i++) {
            UserQuestionService.Question question = questions.get(i);
            UserQuestionService.Answer answer = i < answers.size()
                    ? answers.get(i) : new UserQuestionService.Answer(List.of(), "");
            sb.append('\n').append(i + 1).append(". ");
            if (!question.header().isBlank()) {
                sb.append('[').append(question.header()).append("] ");
            }
            sb.append(question.question()).append('\n');
            sb.append("   选择（").append(question.multiSelect() ? "多选" : "单选").append("）：");
            if (answer.isEmpty()) {
                sb.append("（用户跳过了这一题）\n");
                continue;
            }
            sb.append('\n');
            for (String selected : answer.selected()) {
                sb.append("   - ").append(selected).append('\n');
            }
            if (!answer.other().isBlank()) {
                sb.append("   - （用户补充）：").append(answer.other()).append('\n');
            }
        }
        sb.append("\n请按用户的选择继续。");
        return sb.toString();
    }

    /** 从会话键推断团队 id：团队成员的会话形如 {@code agent:<id>}，团队会话形如 {@code team:<id>}。 */
    private static String teamIdOf(String sessionKey) {
        if (sessionKey == null) {
            return "";
        }
        if (sessionKey.startsWith("team:")) {
            return sessionKey.substring("team:".length());
        }
        return "";
    }

    private static String asText(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static boolean asBoolean(Object value) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        return value instanceof String text && "true".equalsIgnoreCase(text.trim());
    }

    @Override
    public void setSessionKey(String sessionKey) {
        if (sessionKey == null) {
            this.sessionKey.remove();
        } else {
            this.sessionKey.set(sessionKey);
        }
    }

    @Override
    public void clearSessionKey() {
        sessionKey.remove();
    }

    @Override
    public void setExecutionContext(AgentExecutionContext context) {
        if (context == null) {
            executionContext.remove();
        } else {
            executionContext.set(context);
        }
    }

    @Override
    public void clearExecutionContext() {
        executionContext.remove();
    }
}
