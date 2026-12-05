package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import lombok.Setter;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 问询代理：Agent 在计划/执行过程中向人类提问，并阻塞等待作答。
 *
 * <p>与 {@link com.zl.ai.gladosclaw.security.SecurityApprovalService} 同构（Pending + CompletableFuture
 * + resolve + 取消注册 + 超时），区别在于本服务承载的是"多题、单选/多选、可自由填写"的开放式问询，
 * 而审批承载的是"允许/拒绝"的权限决策。两者刻意保持独立：审批是安全边界，问询是交互体验，
 * 混在一起会让"拒绝"和"未作答"的语义纠缠不清。</p>
 *
 * <h2>路由</h2>
 * <p>{@link PendingQuestion#sessionKey} 是发起问询的会话（团队模式下可能是 {@code agent:worker}）；
 * {@link PendingQuestion#originSessionKey} 是<b>应当作答的人类会话</b>。团队模式下两者不同——
 * 问询统一路由给发起该团队任务的人，避免多个成员抢答同一个弹窗。两者相同表示主对话自问自答。</p>
 *
 * <h2>阻塞与取消</h2>
 * <p>问询默认等待 {@value #DEFAULT_TIMEOUT_MINUTES} 分钟；超时或本轮执行被取消都会让
 * {@link #ask} 返回空列表，由调用方（工具）把"用户未作答"如实告诉模型，而不是伪造一个答案。</p>
 */
public final class UserQuestionService {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.question");

    /** 一次问询最多几道题（与 Claude Code 的 AskUserQuestion 对齐）。 */
    public static final int MAX_QUESTIONS = 4;
    /** 每道题最多几个选项。 */
    public static final int MAX_OPTIONS = 4;
    /** 每道题至少要有选项，否则模型应该直接把问题写在回复里而不是发起问询。 */
    public static final int MIN_OPTIONS = 2;
    /** Web 问询的默认等待时长（分钟）；到期后停止当前执行，避免悬挂任务。 */
    public static final int DEFAULT_TIMEOUT_MINUTES = 5;

    /** 待作答的问询，按 id 索引。 */
    private final ConcurrentHashMap<String, PendingQuestion> pending = new ConcurrentHashMap<>();

    /** 新问询的即时回调（CLI 用它弹终端选题；Web 走轮询，不需要）。 */
    @Setter
    private volatile Consumer<PendingQuestion> onPending;

    /** 等待时长；0 表示不设超时（一直等到作答或本轮取消）。 */
    private volatile long timeoutMillis = TimeUnit.MINUTES.toMillis(DEFAULT_TIMEOUT_MINUTES);

    /**
     * 把"发起问询的会话"解析成"应当作答的人类会话"。
     *
     * <p>默认恒等（主对话自问自答）。团队模式注入解析器，把 {@code agent:worker} 这类
     * 成员会话映射回发起该团队任务的人，从而保证问询只推给发起人。</p>
     */
    private volatile java.util.function.UnaryOperator<String> originResolver =
            java.util.function.UnaryOperator.identity();

    /** 一道题。 */
    public record Question(String header, String question, boolean multiSelect, List<Option> options) {
        public Question {
            options = options == null ? List.of() : List.copyOf(options);
        }
    }

    /** 一个选项。{@code description} 可空，用于补充取舍代价。 */
    public record Option(String label, String description) {
    }

    /** 用户对一道题的作答。{@code selected} 是选中的选项文本，{@code other} 是自由输入。 */
    public record Answer(List<String> selected, String other) {
        public Answer {
            selected = selected == null ? List.of() : List.copyOf(selected);
            other = other == null ? "" : other;
        }

        /** 该题是否什么都没答（用户跳过了它）。 */
        public boolean isEmpty() {
            return selected.isEmpty() && other.isBlank();
        }
    }

    /** 一道待作答的问询。 */
    public static final class PendingQuestion {
        public final String id;
        /** 发起问询的会话（团队模式下可能是 agent:xxx）。 */
        public final String sessionKey;
        /** 应当作答的人类会话；与 {@link #sessionKey} 相同表示主对话。 */
        public final String originSessionKey;
        /** 团队 id；非团队场景为空串。 */
        public final String teamId;
        /** 发起该问询的 Agent 名称（团队模式下用于告诉用户"谁在问"）。 */
        public final String askedBy;
        public final List<Question> questions;
        public final long createdAt;
        public final long expiresAt;

        private final transient CompletableFuture<List<Answer>> decision = new CompletableFuture<>();
        private final List<Answer> collectedAnswers;
        private final Runnable cancelExecution;
        private int nextQuestionIndex;

        PendingQuestion(String sessionKey, String originSessionKey, String teamId, String askedBy,
                        List<Question> questions, long timeoutMillis, Runnable cancelExecution) {
            this.id = UUID.randomUUID().toString();
            this.sessionKey = sessionKey == null ? "" : sessionKey;
            this.originSessionKey = originSessionKey == null || originSessionKey.isBlank()
                    ? this.sessionKey : originSessionKey;
            this.teamId = teamId == null ? "" : teamId;
            this.askedBy = askedBy == null ? "" : askedBy;
            this.questions = List.copyOf(questions);
            this.collectedAnswers = new ArrayList<>();
            for (int i = 0; i < this.questions.size(); i++) {
                this.collectedAnswers.add(new Answer(List.of(), ""));
            }
            this.cancelExecution = cancelExecution == null ? () -> { } : cancelExecution;
            this.createdAt = System.currentTimeMillis();
            this.expiresAt = timeoutMillis > 0 ? this.createdAt + timeoutMillis : 0L;
        }

        /** 团队问询（发起会话 ≠ 作答会话）时为 true。 */
        public boolean isDelegated() {
            return !originSessionKey.equals(sessionKey);
        }

        public synchronized int currentQuestionIndex() {
            return nextQuestionIndex;
        }

        private synchronized List<Answer> collectedAnswers() {
            return List.copyOf(collectedAnswers);
        }

        private synchronized boolean addAnswer(int index, Answer answer) {
            if (index != nextQuestionIndex || index < 0 || index >= questions.size()) return false;
            collectedAnswers.set(index, answer == null ? new Answer(List.of(), "") : answer);
            nextQuestionIndex++;
            return true;
        }

        private synchronized boolean isComplete() {
            return nextQuestionIndex >= questions.size();
        }

        private void cancelExecution() {
            cancelExecution.run();
        }
    }

    /** 逐题提交后的服务端进度，避免客户端自行决定问询是否完成。 */
    public record AnswerProgress(boolean accepted, boolean completed, int currentIndex, int totalQuestions) { }

    public void setTimeoutMinutes(int minutes) {
        this.timeoutMillis = TimeUnit.MINUTES.toMillis(Math.max(0, minutes));
    }

    /**
     * 直接以毫秒设置等待时长。
     *
     * <p>生产配置走 {@link #setTimeoutMinutes(int)}；本方法供需要亚分钟精度的调用方与测试使用。</p>
     */
    public void setTimeoutMillis(long millis) {
        this.timeoutMillis = Math.max(0L, millis);
    }

    /** 注入会话→作答人的解析器（团队模式用），传 null 恢复恒等。 */
    public void setOriginResolver(java.util.function.UnaryOperator<String> resolver) {
        this.originResolver = resolver == null
                ? java.util.function.UnaryOperator.identity() : resolver;
    }

    /** 当前等待时长（分钟）；0 表示不设超时。 */
    public int getTimeoutMinutes() {
        return (int) TimeUnit.MILLISECONDS.toMinutes(timeoutMillis);
    }

    /**
     * 发起一次问询并阻塞等待作答。
     *
     * @param sessionKey       发起问询的会话
     * @param originSessionKey 应当作答的人类会话（团队模式下传入发起人会话；主对话传 null）
     * @param teamId           团队 id，非团队场景传 null
     * @param askedBy          提问的 Agent 名称，可空
     * @param questions        题目列表，必须非空且每题选项数在 [{@value #MIN_OPTIONS}, {@value #MAX_OPTIONS}] 内
     * @param token            本轮执行的取消令牌，可空
     * @return 与 {@code questions} 一一对应的作答；超时/取消时返回空列表
     */
    public List<Answer> ask(String sessionKey, String originSessionKey, String teamId, String askedBy,
                            List<Question> questions, CancellationToken token) {
        if (questions == null || questions.isEmpty()) {
            return List.of();
        }
        // 调用方没指定作答人时，交给解析器决定（团队模式 = 发起人；主对话 = 自己）
        String resolvedOrigin = originSessionKey == null || originSessionKey.isBlank()
                ? originResolver.apply(sessionKey) : originSessionKey;
        long timeout = timeoutMillis;
        PendingQuestion question = new PendingQuestion(sessionKey, resolvedOrigin, teamId, askedBy,
                questions, timeout, token == null ? null : token::cancel);
        pending.put(question.id, question);
        logger.info("User question asked", Map.of(
                "questionId", question.id,
                "sessionKey", question.sessionKey,
                "originSessionKey", question.originSessionKey,
                "teamId", question.teamId,
                "count", String.valueOf(questions.size())));

        CancellationToken.Registration cancellation = token == null
                ? () -> { }
                : token.onCancel(() -> question.decision.complete(List.of()));
        Consumer<PendingQuestion> listener = onPending;
        if (listener != null) {
            try {
                listener.accept(question);
            } catch (RuntimeException e) {
                // 交互层异常不应把问询卡死：记录后继续走等待/超时逻辑
                logger.warn("User question listener failed", Map.of(
                        "questionId", question.id,
                        "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            }
        }
        try {
            return timeout > 0
                    ? question.decision.get(timeout, TimeUnit.MILLISECONDS)
                    : question.decision.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        } catch (TimeoutException e) {
            question.cancelExecution();
            logger.info("User question timed out", Map.of("questionId", question.id));
            return List.of();
        } catch (Exception e) {
            logger.info("User question timed out or failed", Map.of(
                    "questionId", question.id,
                    "reason", e.getClass().getSimpleName()));
            return List.of();
        } finally {
            cancellation.close();
            pending.remove(question.id, question);
        }
    }

    /** 用户提交作答，唤醒被阻塞的调用方。 */
    public boolean answer(String questionId, List<Answer> answers) {
        if (questionId == null) {
            return false;
        }
        PendingQuestion question = pending.get(questionId);
        if (question == null) {
            return false;
        }
        List<Answer> normalized = normalize(answers, question.questions.size());
        boolean resolved;
        synchronized (question) {
            resolved = question.decision.complete(normalized);
        }
        if (resolved) {
            logger.info("User question answered", Map.of(
                    "questionId", questionId,
                    "sessionKey", question.sessionKey,
                    "answered", String.valueOf(!normalized.isEmpty())));
        }
        return resolved;
    }

    /** 逐题提交；只有最后一题才释放阻塞中的 Agent。 */
    public AnswerProgress answerQuestion(String questionId, int questionIndex, Answer answer) {
        if (questionId == null) return new AnswerProgress(false, false, -1, 0);
        PendingQuestion question = pending.get(questionId);
        if (question == null) return new AnswerProgress(false, false, -1, 0);
        Answer normalized = normalize(List.of(answer == null ? new Answer(List.of(), "") : answer), 1).get(0);
        if (!question.addAnswer(questionIndex, normalized)) {
            return new AnswerProgress(false, false, question.currentQuestionIndex(), question.questions.size());
        }
        boolean completed = question.isComplete();
        if (completed) question.decision.complete(question.collectedAnswers());
        return new AnswerProgress(true, completed, question.currentQuestionIndex(), question.questions.size());
    }

    /** 放弃某个问询（用户关闭弹窗），取消当前执行而不是让 Agent 继续猜测。 */
    public boolean dismiss(String questionId) {
        return cancel(questionId);
    }

    /** 取消问询并触发所属执行上下文的取消令牌。 */
    public boolean cancel(String questionId) {
        if (questionId == null) return false;
        PendingQuestion question = pending.get(questionId);
        if (question == null) return false;
        question.cancelExecution();
        // 有取消令牌时，cancelExecution 会先通过监听器完成 future；问询本身仍然存在，
        // 因此这里按“找到并已发起取消”返回成功，而不是依赖 future.complete 的竞争结果。
        question.decision.complete(List.of());
        return true;
    }

    public Collection<PendingQuestion> getPending() {
        return pending.values();
    }

    /** 只取某个作答会话应当看到的问询（团队模式下避免把别人的弹窗推到当前页面）。 */
    public List<PendingQuestion> getPendingFor(String originSessionKey) {
        List<PendingQuestion> result = new ArrayList<>();
        for (PendingQuestion question : pending.values()) {
            if (originSessionKey == null || originSessionKey.isBlank()
                    || originSessionKey.equals(question.originSessionKey)) {
                result.add(question);
            }
        }
        return result;
    }

    /** 本轮执行被取消时，丢弃它遗留的问询。 */
    public void cancelForSession(String sessionKey) {
        if (sessionKey == null) {
            return;
        }
        for (PendingQuestion question : pending.values()) {
            if (sessionKey.equals(question.sessionKey)) {
                cancel(question.id);
            }
        }
    }

    /** 补齐答案条数，保证与题目一一对应；缺失的题按"未作答"处理。 */
    private static List<Answer> normalize(List<Answer> answers, int expected) {
        if (answers == null || answers.isEmpty()) {
            return List.of();
        }
        List<Answer> normalized = new ArrayList<>(expected);
        for (int i = 0; i < expected; i++) {
            Answer answer = i < answers.size() && answers.get(i) != null
                    ? answers.get(i) : new Answer(List.of(), "");
            // 去重但保留用户勾选顺序，避免前端重复提交同一选项
            normalized.add(new Answer(new ArrayList<>(new LinkedHashSet<>(answer.selected())), answer.other()));
        }
        return normalized;
    }
}
