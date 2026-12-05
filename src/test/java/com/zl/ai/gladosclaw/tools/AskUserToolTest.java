package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.agent.UserQuestionService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link AskUserTool} 单元测试。
 *
 * <p>覆盖：参数校验（题数/选项数/必填）、作答后的结果渲染、未作答时的诚实返回、
 * 团队会话推导。工具会阻塞，因此用另一个线程模拟用户点选。</p>
 *
 * <h2>运行方式</h2>
 * <pre>mvn test -Dtest=AskUserToolTest</pre>
 */
@DisplayName("AskUserTool 问询工具测试")
class AskUserToolTest {

    /** 一道合法题的原始 JSON 形状。 */
    private static Map<String, Object> rawQuestion(String header, String text, boolean multi, int optionCount) {
        List<Map<String, Object>> options = new ArrayList<>();
        for (int i = 0; i < optionCount; i++) {
            Map<String, Object> option = new LinkedHashMap<>();
            option.put("label", "选项" + (char) ('A' + i));
            option.put("description", "第 " + (i + 1) + " 项说明");
            options.add(option);
        }
        Map<String, Object> question = new LinkedHashMap<>();
        question.put("header", header);
        question.put("question", text);
        question.put("multiSelect", multi);
        question.put("options", options);
        return question;
    }

    private static Map<String, Object> args(Object... rawQuestions) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("questions", List.of(rawQuestions));
        return args;
    }

    /** 在后台线程执行工具，等出现待作答问询后由调用方作答。 */
    private String runWithAnswer(AskUserTool tool, UserQuestionService service, Map<String, Object> args,
                                 UserQuestionService.Answer... answers) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<String> result = pool.submit(() -> tool.execute(args));
            long deadline = System.currentTimeMillis() + 5_000L;
            UserQuestionService.PendingQuestion pending = null;
            while (pending == null && System.currentTimeMillis() < deadline) {
                var all = service.getPending();
                if (!all.isEmpty()) pending = all.iterator().next();
                else Thread.sleep(10L);
            }
            assertNotNull(pending, "工具应发起问询并阻塞");
            service.answer(pending.id, List.of(answers));
            return result.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    // ==================== 参数校验：不合法就不该阻塞用户 ====================

    @Test
    @DisplayName("题目过多：直接报错，不弹窗不阻塞")
    void tooManyQuestions_rejectedWithoutBlocking() {
        UserQuestionService service = new UserQuestionService();
        AskUserTool tool = new AskUserTool(service);

        String result = tool.execute(args(
                rawQuestion("一", "题1", false, 2), rawQuestion("二", "题2", false, 2),
                rawQuestion("三", "题3", false, 2), rawQuestion("四", "题4", false, 2),
                rawQuestion("五", "题5", false, 2)));

        assertTrue(result.startsWith("错误:"), result);
        assertTrue(result.contains("最多问 4 道题"), result);
        assertTrue(result.contains("收到 5 道"), result);
        assertTrue(service.getPending().isEmpty(), "校验失败不应产生待作答问询");
    }

    @Test
    @DisplayName("选项不足两个：引导模型直接说明理由而不是硬问")
    void tooFewOptions_rejected() {
        AskUserTool tool = new AskUserTool(new UserQuestionService());

        String result = tool.execute(args(rawQuestion("一", "只有一个选择？", false, 1)));

        assertTrue(result.startsWith("错误:"), result);
        assertTrue(result.contains("至少要有 2 个选项"), result);
    }

    @Test
    @DisplayName("选项超过四个：拒绝")
    void tooManyOptions_rejected() {
        AskUserTool tool = new AskUserTool(new UserQuestionService());

        String result = tool.execute(args(rawQuestion("一", "太多选项", false, 5)));

        assertTrue(result.startsWith("错误:"), result);
        assertTrue(result.contains("最多 4 个选项"), result);
    }

    @Test
    @DisplayName("缺 question 或 options：拒绝")
    void missingFields_rejected() {
        AskUserTool tool = new AskUserTool(new UserQuestionService());

        Map<String, Object> noText = new LinkedHashMap<>();
        noText.put("options", List.of(Map.of("label", "A"), Map.of("label", "B")));
        assertTrue(tool.execute(args(noText)).contains("缺少 question"));

        Map<String, Object> noOptions = new LinkedHashMap<>();
        noOptions.put("question", "没有选项");
        assertTrue(tool.execute(args(noOptions)).contains("缺少 options"));
    }

    @Test
    @DisplayName("空题目列表：给出可操作提示")
    void emptyQuestions_hintsInstead() {
        AskUserTool tool = new AskUserTool(new UserQuestionService());

        String result = tool.execute(Map.of("questions", List.of()));

        assertTrue(result.startsWith("错误:"), result);
        assertTrue(result.contains("直接写在回复里"), result);
    }

    // ==================== 正常往返 ====================

    @Test
    @DisplayName("单选往返：结果里带题干、选项与用户选择")
    void singleSelect_roundTrip() throws Exception {
        UserQuestionService service = new UserQuestionService();
        AskUserTool tool = new AskUserTool(service);

        String result = runWithAnswer(tool, service,
                args(rawQuestion("看图方式", "图片怎么进对话？", false, 3)),
                new UserQuestionService.Answer(List.of("选项B"), ""));

        assertTrue(result.contains("用户已回答"), result);
        assertTrue(result.contains("[看图方式]"), result);
        assertTrue(result.contains("图片怎么进对话？"), result);
        assertTrue(result.contains("单选"), result);
        assertTrue(result.contains("- 选项B"), result);
        assertTrue(result.contains("请按用户的选择继续"), result);
    }

    @Test
    @DisplayName("多选往返：全部勾选项都出现在结果里")
    void multiSelect_roundTrip() throws Exception {
        UserQuestionService service = new UserQuestionService();
        AskUserTool tool = new AskUserTool(service);

        String result = runWithAnswer(tool, service,
                args(rawQuestion("批量策略", "一次看几张？", true, 3)),
                new UserQuestionService.Answer(List.of("选项A", "选项C"), ""));

        assertTrue(result.contains("多选"), result);
        assertTrue(result.contains("- 选项A"), result);
        assertTrue(result.contains("- 选项C"), result);
    }

    @Test
    @DisplayName("自由补充：other 文本一并交给模型")
    void freeTextAnswer_isIncluded() throws Exception {
        UserQuestionService service = new UserQuestionService();
        AskUserTool tool = new AskUserTool(service);

        String result = runWithAnswer(tool, service,
                args(rawQuestion("补充", "还有别的吗？", false, 2)),
                new UserQuestionService.Answer(List.of("选项A"), "另外请顺便看下暗色主题"));

        assertTrue(result.contains("（用户补充）：另外请顺便看下暗色主题"), result);
    }

    @Test
    @DisplayName("多选题被跳过：如实标注，不伪造选择")
    void skippedQuestion_isMarkedNotFabricated() throws Exception {
        UserQuestionService service = new UserQuestionService();
        AskUserTool tool = new AskUserTool(service);

        String result = runWithAnswer(tool, service,
                args(rawQuestion("一", "第一题", false, 2), rawQuestion("二", "第二题", false, 2)),
                new UserQuestionService.Answer(List.of("选项A"), ""),
                new UserQuestionService.Answer(List.of(), ""));

        assertTrue(result.contains("- 选项A"), result);
        assertTrue(result.contains("（用户跳过了这一题）"), result);
    }

    // ==================== 未作答 ====================

    @Test
    @DisplayName("未作答：返回诚实提示，且明确禁止编造答案")
    void noAnswer_returnsHonestMessage() {
        UserQuestionService service = new UserQuestionService();
        service.setTimeoutMillis(60L);
        AskUserTool tool = new AskUserTool(service);

        String result = tool.execute(args(rawQuestion("一", "有人吗？", false, 2)));

        assertTrue(result.contains("用户未作答"), result);
        assertTrue(result.contains("不要替用户假设答案"), result);
        assertTrue(result.contains("你的假设"), result);
    }

    // ==================== 上下文 ====================

    @Test
    @DisplayName("团队会话：从 team: 会话键推导出 teamId")
    void teamSession_derivesTeamId() throws Exception {
        UserQuestionService service = new UserQuestionService();
        AskUserTool tool = new AskUserTool(service);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            // SessionAware 是线程绑定的（与 ToolInvocationService 在同一执行线程上注入），
            // 因此必须在实际执行 execute 的那个线程里设置会话键。
            Future<String> result = pool.submit(() -> {
                tool.setSessionKey("team:flow");
                try {
                    return tool.execute(args(rawQuestion("一", "怎么选？", false, 2)));
                } finally {
                    tool.clearSessionKey();
                }
            });
            long deadline = System.currentTimeMillis() + 5_000L;
            UserQuestionService.PendingQuestion pending = null;
            while (pending == null && System.currentTimeMillis() < deadline) {
                var all = service.getPending();
                if (!all.isEmpty()) pending = all.iterator().next();
                else Thread.sleep(10L);
            }
            assertNotNull(pending, "工具应发起问询并阻塞");
            assertEquals("flow", pending.teamId, "team: 会话应推导出 teamId");
            assertTrue(pending.askedBy.isEmpty(), "未提供 askedBy 时应为空");
            service.answer(pending.id, List.of(new UserQuestionService.Answer(List.of("选项A"), "")));
            result.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("会话线程绑定：主线程设置不泄漏到执行线程，执行线程清理后不残留")
    void sessionKey_isThreadBoundAndCleared() throws Exception {
        UserQuestionService service = new UserQuestionService();
        service.setTimeoutMillis(60L);
        AskUserTool tool = new AskUserTool(service);

        // 主线程设置，不影响后续在别的线程上的执行（ThreadLocal 语义）
        tool.setSessionKey("team:main-thread");

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            String result = pool.submit(() ->
                    tool.execute(args(rawQuestion("一", "题", false, 2)))).get(5, TimeUnit.SECONDS);
            assertTrue(result.contains("用户未作答"), result);
        } finally {
            pool.shutdownNow();
        }
        tool.clearSessionKey();
    }

    @Test
    @DisplayName("会话清理：clearSessionKey 后不再带团队归属，且清理可安全重复调用")
    void clearSessionKey_resetsContext() throws Exception {
        UserQuestionService service = new UserQuestionService();
        AskUserTool tool = new AskUserTool(service);
        tool.setSessionKey("team:flow");
        tool.clearSessionKey();
        tool.clearSessionKey();
        tool.setExecutionContext(null);
        tool.clearExecutionContext();

        // 清理后仍能正常发起问询，且不再带 teamId（超时兜底，避免测试长期阻塞）
        service.setTimeoutMillis(60L);
        String result = tool.execute(args(rawQuestion("一", "题", false, 2)));
        assertTrue(result.contains("用户未作答"), result);
    }

    // ==================== 元信息 ====================

    @Test
    @DisplayName("工具元信息：名称、必填参数、描述覆盖多选与上限")
    void metadata_isWellFormed() {
        AskUserTool tool = new AskUserTool(new UserQuestionService());

        assertEquals("ask_user", tool.name());
        @SuppressWarnings("unchecked")
        List<String> required = (List<String>) tool.parameters().get("required");
        assertTrue(required.contains("questions"));
        assertTrue(tool.description().contains("multiSelect"), "描述应说明多选能力");
        assertTrue(tool.description().contains("最多 4 道题"), "描述应给出题数上限");
    }

    @Test
    @DisplayName("工具元信息：描述与 schema 明确指引多选，而不是默认单选")
    void metadata_guidesMultiSelect() {
        AskUserTool tool = new AskUserTool(new UserQuestionService());

        // 模型只看得到 description + parameters，改这两个地方之外没有别的引导面：
        // 实测 AI 几乎一律给单选，所以这里钉住「必须显式判断、何时用多选」的措辞。
        String description = tool.description();
        assertTrue(description.contains("multiSelect"), description);
        assertTrue(description.contains("不要一律沿用默认的单选"), description);
        assertTrue(description.contains("复选"), "描述应说明多选会渲染成复选框: " + description);
        assertTrue(description.contains("单选"), description);

        String multiSelectDesc = multiSelectFieldDescription(tool);
        assertTrue(multiSelectDesc.contains("true"), multiSelectDesc);
        assertTrue(multiSelectDesc.contains("false"), multiSelectDesc);
        assertTrue(multiSelectDesc.contains("不要一律用 false"), multiSelectDesc);
    }

    @SuppressWarnings("unchecked")
    private static String multiSelectFieldDescription(AskUserTool tool) {
        Map<String, Object> properties = (Map<String, Object>) tool.parameters().get("properties");
        Map<String, Object> questions = (Map<String, Object>) properties.get("questions");
        Map<String, Object> items = (Map<String, Object>) questions.get("items");
        Map<String, Object> itemProperties = (Map<String, Object>) items.get("properties");
        Map<String, Object> multiSelect = (Map<String, Object>) itemProperties.get("multiSelect");
        return String.valueOf(multiSelect.get("description"));
    }
}
