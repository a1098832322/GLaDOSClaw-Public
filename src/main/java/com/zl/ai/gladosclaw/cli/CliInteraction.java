package com.zl.ai.gladosclaw.cli;

import com.zl.ai.gladosclaw.agent.UserQuestionService;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import lombok.RequiredArgsConstructor;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Scanner;
import java.util.Set;

/**
 * 终端交互层：把 Agent 抛给人类的两类请求渲染成"可以在终端作答的选择题"。
 *
 * <ol>
 *   <li><b>问询</b>（{@code ask_user} 工具）——用户直接在终端选。由
 *       {@link UserQuestionService#setOnPending} 回调触发，运行在提问的 Agent 线程上。</li>
 *   <li><b>安全审批</b>——Agent 要越权/执行敏感命令时的允许/拒绝。由后台轮询线程触发。</li>
 * </ol>
 *
 * <h2>为什么审批要单独做</h2>
 * <p>修复既有缺陷：{@code SecurityApprovalService} 早已注入 CLI，但 CLI 从没有任何地方调用
 * {@code resolve()}，所以在 CLI 模式下触发安全审批会静默阻塞十分钟后按"拒绝"处理。
 * 这里补上终端应答。</p>
 *
 * <h2>线程安全</h2>
 * <p>两类提示可能来自不同线程（Agent worker 线程 / 轮询线程），而终端只有一个。所有读写
 * stdin/stdout 的动作都在 {@code terminalLock} 下串行化，避免提示文本互相穿插、
 * 或两个提示同时抢读一行输入。</p>
 */
@RequiredArgsConstructor
public final class CliInteraction implements AutoCloseable {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("cli.interaction");

    /** 轮询安全审批的间隔；审批是阻塞式等待，用较短间隔换取不明显的等待感。 */
    private static final long APPROVAL_POLL_MILLIS = 250L;

    private final Scanner scanner;
    private final UserQuestionService questions;
    private final SecurityApprovalService approvals;
    private final Object terminalLock = new Object();

    /** 已经提示过的审批 id，避免重复弹同一项。 */
    private final Set<String> promptedApprovals = new LinkedHashSet<>();

    private volatile Thread approvalPoller;
    private volatile boolean running;

    /** 接管问询并启动审批轮询。 */
    public void start() {
        running = true;
        if (questions != null) {
            questions.setOnPending(this::promptQuestion);
        }
        if (approvals != null) {
            Thread poller = new Thread(this::approvalLoop, "glados-cli-approval");
            poller.setDaemon(true);
            approvalPoller = poller;
            poller.start();
        }
    }

    @Override
    public void close() {
        running = false;
        if (questions != null) {
            questions.setOnPending(null);
        }
        Thread poller = approvalPoller;
        if (poller != null) {
            poller.interrupt();
            approvalPoller = null;
        }
    }

    // ==================== 问询 ====================

    /**
     * 在终端渲染一次问询并等待作答。由提问线程直接调用（它本来就在阻塞等待）。
     */
    void promptQuestion(UserQuestionService.PendingQuestion pending) {
        synchronized (terminalLock) {
            List<UserQuestionService.Answer> answers = new ArrayList<>();
            for (UserQuestionService.Question question : pending.questions) {
                answers.add(promptOne(pending, question));
            }
            if (!questions.answer(pending.id, answers)) {
                // 已经超时/被取消：不必再提示，直接放行
                return;
            }
        }
        System.out.println("✅ 已收到你的选择，继续执行…\n");
    }

    private UserQuestionService.Answer promptOne(UserQuestionService.PendingQuestion pending,
                                                 UserQuestionService.Question question) {
        System.out.println();
        System.out.println("──────────────────────────────────────────────");
        System.out.println("🤔 AI 有问题想确认" + (pending.isDelegated() ? "（来自团队任务）" : ""));
        System.out.println("──────────────────────────────────────────────");
        if (!question.header().isBlank()) {
            System.out.println("【" + question.header() + "】");
        }
        System.out.println(question.question());
        System.out.println();
        for (int i = 0; i < question.options().size(); i++) {
            UserQuestionService.Option option = question.options().get(i);
            StringBuilder line = new StringBuilder("  ").append(i + 1).append(") ").append(option.label());
            if (option.description() != null && !option.description().isBlank()) {
                line.append("  — ").append(option.description());
            }
            System.out.println(line);
        }
        System.out.println();
        if (question.multiSelect()) {
            System.out.println("多选：输入序号（如 1,3 或 1 3），直接回车表示跳过。也可直接输入文字补充。");
        } else {
            System.out.println("单选：输入序号，直接回车表示跳过。也可直接输入文字补充。");
        }

        String input = readLine();
        return parseAnswer(input, question);
    }

    /** 把一行输入解析成作答：纯序号=选项；空=跳过；其他内容=自由补充。 */
    private static UserQuestionService.Answer parseAnswer(String input, UserQuestionService.Question question) {
        String text = input == null ? "" : input.trim();
        if (text.isEmpty()) {
            return new UserQuestionService.Answer(List.of(), "");
        }
        String[] tokens = text.split("[,，\\s]+");
        List<String> selected = new ArrayList<>();
        boolean allNumeric = true;
        for (String token : tokens) {
            if (token.isEmpty()) {
                continue;
            }
            int index = parseIndex(token);
            if (index < 1 || index > question.options().size()) {
                allNumeric = false;
                break;
            }
            selected.add(question.options().get(index - 1).label());
        }
        if (!allNumeric || selected.isEmpty()) {
            // 用户输入的不是序号，当作自由补充，避免他以为"系统没听懂"还得重来
            return new UserQuestionService.Answer(List.of(), text);
        }
        if (!question.multiSelect() && selected.size() > 1) {
            // 单选题给了多个序号：只取第一个，并明确告知
            System.out.println("（这是单选题，已采用第一个：" + selected.get(0) + "）");
            selected = selected.subList(0, 1);
        }
        return new UserQuestionService.Answer(selected, "");
    }

    private static int parseIndex(String token) {
        try {
            return Integer.parseInt(token);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    // ==================== 安全审批 ====================

    private void approvalLoop() {
        while (running) {
            try {
                for (SecurityApprovalService.PendingApproval approval : approvals.getPending()) {
                    if (!running) {
                        return;
                    }
                    if (promptedApprovals.add(approval.id)) {
                        promptApproval(approval);
                    }
                }
                Thread.sleep(APPROVAL_POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                // 轮询线程不能因为一次渲染失败就整体退出，否则后续审批又会退化成静默阻塞
                logger.warn("Approval prompt failed", java.util.Map.of(
                        "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            }
        }
    }

    private void promptApproval(SecurityApprovalService.PendingApproval approval) {
        synchronized (terminalLock) {
            System.out.println();
            System.out.println("──────────────────────────────────────────────");
            System.out.println("🔐 AI 请求受限权限，需要你确认");
            System.out.println("──────────────────────────────────────────────");
            System.out.println("权限：" + approval.permission);
            if (approval.justification != null && !approval.justification.isBlank()) {
                System.out.println("理由：" + approval.justification);
            }
            if (approval.command != null && !approval.command.isBlank()) {
                System.out.println("内容：" + approval.command);
            }
            System.out.println();
            System.out.println("  1) 允许本次");
            System.out.println("  2) 允许当前会话");
            System.out.println("  3) 拒绝");
            System.out.println("请输入序号（直接回车 = 拒绝）：");

            String input = readLine();
            SecurityApprovalService.ApprovalScope scope;
            boolean approved;
            switch (input == null ? "" : input.trim()) {
                case "1" -> {
                    approved = true;
                    scope = SecurityApprovalService.ApprovalScope.ONCE;
                }
                case "2" -> {
                    approved = true;
                    scope = SecurityApprovalService.ApprovalScope.SESSION;
                }
                default -> {
                    approved = false;
                    scope = SecurityApprovalService.ApprovalScope.ONCE;
                }
            }
            boolean resolved = approvals.resolve(approval.id, approved, scope);
            System.out.println(resolved
                    ? (approved ? "✅ 已允许" : "⛔ 已拒绝")
                    : "（该项审批已失效）");
        }
    }

    // ==================== 输入 ====================

    /** 读取一行输入；EOF/异常返回 null，由调用方按"跳过"处理。 */
    private String readLine() {
        try {
            if (!scanner.hasNextLine()) {
                return null;
            }
            return scanner.nextLine();
        } catch (RuntimeException e) {
            return null;
        }
    }
}
