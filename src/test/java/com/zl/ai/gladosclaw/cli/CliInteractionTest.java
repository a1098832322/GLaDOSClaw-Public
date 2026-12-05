package com.zl.ai.gladosclaw.cli;

import com.zl.ai.gladosclaw.agent.UserQuestionService;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Scanner;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link CliInteraction} 端到端测试：用真实的 Scanner + 内存输入流驱动完整提示流程。
 *
 * <p>覆盖：单选/多选/跳过/自由补充的输入解析，以及 CLI 安全审批应答
 * （修复"CLI 下审批静默阻塞十分钟后按拒绝处理"的既有缺陷）。</p>
 *
 * <h2>运行方式</h2>
 * <pre>mvn test -Dtest=CliInteractionTest</pre>
 */
@DisplayName("CliInteraction 终端交互测试")
class CliInteractionTest {

    private static UserQuestionService.Question question(boolean multi, String... labels) {
        List<UserQuestionService.Option> options = new java.util.ArrayList<>();
        for (String label : labels) {
            options.add(new UserQuestionService.Option(label, ""));
        }
        return new UserQuestionService.Question("标签", "怎么选？", multi, options);
    }

    private static Scanner scannerFor(String input) {
        // 显式按 UTF-8 解码测试输入，避免依赖平台默认字符集
        // （中文 Windows 默认 GBK，会让中文输入变乱码导致断言失败）
        return new Scanner(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                StandardCharsets.UTF_8.name());
    }

    /** 在后台线程发起问询，返回作答结果；终端提示由 CliInteraction 消费内存输入流。 */
    private static List<UserQuestionService.Answer> askWithInput(String input,
                                                                 UserQuestionService.Question... questions)
            throws Exception {
        UserQuestionService service = new UserQuestionService();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (CliInteraction interaction = new CliInteraction(scannerFor(input), service, null)) {
            interaction.start();
            Future<List<UserQuestionService.Answer>> result = pool.submit(
                    () -> service.ask("web:s1", null, "", "", List.of(questions), null));
            return result.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    // ==================== 问询输入解析 ====================

    @Test
    @DisplayName("单选：输入序号选中对应选项")
    void singleSelect_picksOption() throws Exception {
        List<UserQuestionService.Answer> answers =
                askWithInput("2\n", question(false, "选项A", "选项B", "选项C"));

        assertEquals(1, answers.size());
        assertEquals(List.of("选项B"), answers.get(0).selected());
        assertTrue(answers.get(0).other().isEmpty());
    }

    @Test
    @DisplayName("多选：逗号或空格分隔都支持，且保留用户勾选顺序")
    void multiSelect_acceptsCommaAndSpace() throws Exception {
        assertEquals(List.of("选项A", "选项C"),
                askWithInput("1,3\n", question(true, "选项A", "选项B", "选项C")).get(0).selected());

        assertEquals(List.of("选项C", "选项A"),
                askWithInput("3 1\n", question(true, "选项A", "选项B", "选项C")).get(0).selected());

        assertEquals(List.of("选项A", "选项B"),
                askWithInput("1，2\n", question(true, "选项A", "选项B", "选项C")).get(0).selected());
    }

    @Test
    @DisplayName("跳过：直接回车记为空作答，不伪造选择")
    void emptyInput_skipsQuestion() throws Exception {
        List<UserQuestionService.Answer> answers =
                askWithInput("\n", question(false, "选项A", "选项B"));

        assertTrue(answers.get(0).isEmpty());
        assertTrue(answers.get(0).selected().isEmpty());
    }

    @Test
    @DisplayName("自由补充：非序号输入按 other 处理，不让用户白输一遍")
    void freeText_becomesOther() throws Exception {
        List<UserQuestionService.Answer> answers =
                askWithInput("你们自己看着办\n", question(false, "选项A", "选项B"));

        assertEquals(List.of(), answers.get(0).selected());
        assertEquals("你们自己看着办", answers.get(0).other());
    }

    @Test
    @DisplayName("单选题给了多个序号：只取第一个")
    void singleSelectWithMultipleNumbers_takesFirst() throws Exception {
        List<UserQuestionService.Answer> answers =
                askWithInput("1 3\n", question(false, "选项A", "选项B", "选项C"));

        assertEquals(List.of("选项A"), answers.get(0).selected());
    }

    @Test
    @DisplayName("序号越界：整条按自由补充处理，而不是静默丢弃")
    void outOfRangeIndex_fallsBackToFreeText() throws Exception {
        List<UserQuestionService.Answer> answers =
                askWithInput("9\n", question(false, "选项A", "选项B"));

        assertEquals(List.of(), answers.get(0).selected());
        assertEquals("9", answers.get(0).other());
    }

    @Test
    @DisplayName("多题：按顺序逐题消费输入")
    void multipleQuestions_answeredInOrder() throws Exception {
        List<UserQuestionService.Answer> answers = askWithInput("1\n\n补充说明\n",
                question(false, "Q1-A", "Q1-B"),
                question(false, "Q2-A", "Q2-B"),
                question(true, "Q3-A", "Q3-B"));

        assertEquals(3, answers.size());
        assertEquals(List.of("Q1-A"), answers.get(0).selected());
        assertTrue(answers.get(1).isEmpty(), "第二题应为跳过");
        assertEquals("补充说明", answers.get(2).other());
    }

    @Test
    @DisplayName("输入流耗尽：按跳过处理，不抛异常不卡死")
    void exhaustedInput_skipsGracefully() throws Exception {
        // 不提供任何输入行
        List<UserQuestionService.Answer> answers =
                askWithInput("", question(false, "选项A", "选项B"));

        assertTrue(answers.get(0).isEmpty(), "无输入应记为跳过");
    }

    // ==================== 安全审批应答（既有缺陷修复） ====================

    @Test
    @DisplayName("审批：输入 1 允许本次，阻塞被立即解除")
    void approval_allowOnce() throws Exception {
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_ONCE,
                runApproval("1\n"));
    }

    @Test
    @DisplayName("审批：输入 2 在支持会话授权的权限上返回 APPROVED_SESSION")
    void approval_allowSession() throws Exception {
        // WORKSPACE_WRITE 是 SandboxMode 之一，会话授权对它生效
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION,
                runApproval("2\n", "WORKSPACE_WRITE"));
    }

    @Test
    @DisplayName("审批：SENSITIVE_OPERATION 即使选「允许当前会话」也降级为仅本次（既有安全语义）")
    void approval_sensitiveOperationNeverGrantsSession() throws Exception {
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_ONCE,
                runApproval("2\n", "SENSITIVE_OPERATION"));
    }

    @Test
    @DisplayName("审批：输入 3 或直接回车都按拒绝处理")
    void approval_reject() throws Exception {
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, runApproval("3\n"));
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, runApproval("\n"));
    }

    /**
     * 触发一次真实的安全审批并等待 CLI 作答。
     *
     * <p>修复前：CLI 从没有代码调用 {@code resolve()}，这个方法会一直挂到十分钟超时后
     * 返回 DENIED。现在应由 {@link CliInteraction} 的轮询线程即刻应答。</p>
     */
    private static SecurityApprovalService.ApprovalDecision runApproval(String input) throws Exception {
        return runApproval(input, "SENSITIVE_OPERATION");
    }

    private static SecurityApprovalService.ApprovalDecision runApproval(String input, String permission)
            throws Exception {
        SecurityApprovalService approvals = new SecurityApprovalService();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (CliInteraction interaction = new CliInteraction(scannerFor(input), null, approvals)) {
            interaction.start();
            Future<SecurityApprovalService.ApprovalDecision> result = pool.submit(
                    () -> approvals.requestDecision("web:s1", permission,
                            "需要执行敏感命令", "rm -rf /tmp/x", "/tmp"));
            return result.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("关闭：close 真的解除问询接管，且可安全重复关闭")
    void close_stopsHandlingQuestions() {
        UserQuestionService service = new UserQuestionService();
        service.setTimeoutMillis(80L);
        CliInteraction interaction = new CliInteraction(scannerFor("1\n"), service, null);
        interaction.start();
        interaction.close();
        interaction.close();

        // 已解除接管：没人自动作答，只能等到超时——证明回调确实被摘掉了
        List<UserQuestionService.Answer> answers =
                service.ask("web:s1", null, "", "", List.of(question(false, "A", "B")), null);

        assertTrue(answers.isEmpty(), "close 后不应再有终端自动作答");
    }
}
