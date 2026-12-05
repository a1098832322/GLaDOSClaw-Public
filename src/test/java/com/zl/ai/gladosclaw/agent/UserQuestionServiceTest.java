package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.runtime.CancellationToken;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link UserQuestionService} 单元测试。
 *
 * <p>覆盖：阻塞-作答往返、超时、取消、放弃、监听回调、团队路由解析、答案补齐与去重。</p>
 *
 * <h2>运行方式</h2>
 * <pre>mvn test -Dtest=UserQuestionServiceTest</pre>
 */
@DisplayName("UserQuestionService 问询代理测试")
class UserQuestionServiceTest {

    private static UserQuestionService.Question question(String text, boolean multi) {
        return new UserQuestionService.Question("标签", text, multi, List.of(
                new UserQuestionService.Option("选项A", "第一项"),
                new UserQuestionService.Option("选项B", "第二项")));
    }

    /** 等到服务里出现待作答问询为止，避免测试依赖固定 sleep。 */
    private static UserQuestionService.PendingQuestion awaitPending(UserQuestionService service) throws Exception {
        long deadline = System.currentTimeMillis() + 5_000L;
        while (System.currentTimeMillis() < deadline) {
            var pending = service.getPending();
            if (!pending.isEmpty()) return pending.iterator().next();
            Thread.sleep(10L);
        }
        fail("等待待作答问询超时");
        return null;
    }

    @Test
    @DisplayName("阻塞往返：answer 唤醒被阻塞的 ask 并原样返回作答")
    void ask_blocksUntilAnswered() throws Exception {
        UserQuestionService service = new UserQuestionService();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<List<UserQuestionService.Answer>> pending =
                    pool.submit(() -> service.ask("web:s1", null, "", "", List.of(question("怎么选？", false)), null));

            UserQuestionService.PendingQuestion asked = awaitPending(service);
            assertEquals("web:s1", asked.sessionKey);
            assertEquals("web:s1", asked.originSessionKey, "主对话场景作答人就是发起会话");
            assertFalse(asked.isDelegated());
            assertEquals(1, asked.questions.size());

            assertTrue(service.answer(asked.id, List.of(
                    new UserQuestionService.Answer(List.of("选项A"), "补充说明"))));

            List<UserQuestionService.Answer> answers = pending.get(5, TimeUnit.SECONDS);
            assertEquals(1, answers.size());
            assertEquals(List.of("选项A"), answers.get(0).selected());
            assertEquals("补充说明", answers.get(0).other());
            assertTrue(service.getPending().isEmpty(), "作答后问询应被移除");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("超时：无人作答时返回空列表而不是抛异常")
    void ask_timesOutReturnsEmpty() {
        UserQuestionService service = new UserQuestionService();
        service.setTimeoutMillis(80L);

        List<UserQuestionService.Answer> answers =
                service.ask("web:s1", null, "", "", List.of(question("在吗？", false)), null);

        assertTrue(answers.isEmpty(), "超时应返回空列表");
        assertTrue(service.getPending().isEmpty(), "超时后不应残留待作答问询");
    }

    @Test
    @DisplayName("取消：本轮执行被取消时立即释放阻塞")
    void ask_cancelledByToken() throws Exception {
        UserQuestionService service = new UserQuestionService();
        CancellationToken token = new CancellationToken();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<List<UserQuestionService.Answer>> pending =
                    pool.submit(() -> service.ask("web:s1", null, "", "", List.of(question("在吗？", false)), token));

            awaitPending(service);
            token.cancel();

            assertTrue(pending.get(5, TimeUnit.SECONDS).isEmpty(), "取消后应返回空列表");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("逐题作答：中间题只推进进度，最后一题才释放 ask")
    void answerQuestion_advancesOneAtATime() throws Exception {
        UserQuestionService service = new UserQuestionService();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<List<UserQuestionService.Answer>> pending = pool.submit(() -> service.ask(
                    "web:s1", null, "", "",
                    List.of(question("第一题", false), question("第二题", true)), null));

            UserQuestionService.PendingQuestion asked = awaitPending(service);
            UserQuestionService.AnswerProgress first = service.answerQuestion(asked.id, 0,
                    new UserQuestionService.Answer(List.of("选项A"), ""));
            assertTrue(first.accepted());
            assertFalse(first.completed());
            assertEquals(1, first.currentIndex());
            assertFalse(pending.isDone(), "第一题提交后 Agent 仍应等待第二题");

            UserQuestionService.AnswerProgress second = service.answerQuestion(asked.id, 1,
                    new UserQuestionService.Answer(List.of("选项B"), "补充"));
            assertTrue(second.accepted());
            assertTrue(second.completed());
            List<UserQuestionService.Answer> answers = pending.get(5, TimeUnit.SECONDS);
            assertEquals(List.of("选项A"), answers.get(0).selected());
            assertEquals(List.of("选项B"), answers.get(1).selected());
            assertEquals("补充", answers.get(1).other());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("逐题作答：乱序或重复题号不会覆盖当前进度")
    void answerQuestion_rejectsOutOfOrder() throws Exception {
        UserQuestionService service = new UserQuestionService();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<List<UserQuestionService.Answer>> pending = pool.submit(() -> service.ask(
                    "web:s1", null, "", "",
                    List.of(question("第一题", false), question("第二题", false)), null));
            UserQuestionService.PendingQuestion asked = awaitPending(service);

            UserQuestionService.AnswerProgress rejected = service.answerQuestion(asked.id, 1,
                    new UserQuestionService.Answer(List.of("选项B"), ""));
            assertFalse(rejected.accepted());
            assertEquals(0, rejected.currentIndex());
            assertFalse(pending.isDone());
            service.dismiss(asked.id);
            pending.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("放弃：dismiss 让调用方按未作答继续")
    void dismiss_releasesWithEmpty() throws Exception {
        UserQuestionService service = new UserQuestionService();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<List<UserQuestionService.Answer>> pending =
                    pool.submit(() -> service.ask("web:s1", null, "", "", List.of(question("在吗？", false)), null));

            UserQuestionService.PendingQuestion asked = awaitPending(service);
            assertTrue(service.dismiss(asked.id));
            assertTrue(pending.get(5, TimeUnit.SECONDS).isEmpty());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("关闭问询：触发执行取消令牌")
    void dismiss_cancelsExecutionToken() throws Exception {
        UserQuestionService service = new UserQuestionService();
        CancellationToken token = new CancellationToken();
        AtomicBoolean cancelled = new AtomicBoolean();
        token.onCancel(() -> cancelled.set(true));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<List<UserQuestionService.Answer>> pending = pool.submit(() -> service.ask(
                    "web:s1", null, "", "", List.of(question("在吗？", false)), token));
            UserQuestionService.PendingQuestion asked = awaitPending(service);
            assertTrue(service.dismiss(asked.id));
            assertTrue(cancelled.get(), "关闭问询必须取消所属执行");
            pending.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("超时：触发执行取消令牌")
    void ask_timeoutCancelsExecutionToken() {
        UserQuestionService service = new UserQuestionService();
        service.setTimeoutMillis(80L);
        CancellationToken token = new CancellationToken();
        AtomicBoolean cancelled = new AtomicBoolean();
        token.onCancel(() -> cancelled.set(true));

        assertTrue(service.ask("web:s1", null, "", "", List.of(question("在吗？", false)), token).isEmpty());
        assertTrue(cancelled.get(), "超时必须取消所属执行");
    }

    @Test
    @DisplayName("监听：新问询立即回调给交互端（CLI 靠它弹终端选题）")
    void onPending_listenerReceivesQuestion() throws Exception {
        UserQuestionService service = new UserQuestionService();
        AtomicReference<UserQuestionService.PendingQuestion> seen = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        service.setOnPending(q -> {
            seen.set(q);
            latch.countDown();
        });

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<List<UserQuestionService.Answer>> pending =
                    pool.submit(() -> service.ask("web:s1", null, "", "", List.of(question("在吗？", false)), null));

            assertTrue(latch.await(5, TimeUnit.SECONDS), "监听器应被回调");
            service.dismiss(seen.get().id);
            pending.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("监听器抛异常不应把问询卡死")
    void onPending_listenerFailureIsIsolated() {
        UserQuestionService service = new UserQuestionService();
        service.setTimeoutMillis(80L);
        service.setOnPending(q -> {
            throw new IllegalStateException("terminal gone");
        });

        List<UserQuestionService.Answer> answers =
                service.ask("web:s1", null, "", "", List.of(question("在吗？", false)), null);

        assertTrue(answers.isEmpty(), "监听器炸了也应正常走到超时返回");
    }

    @Test
    @DisplayName("团队路由：解析器把成员会话映射回发起人，且只推给发起人")
    void originResolver_routesToInitiator() throws Exception {
        UserQuestionService service = new UserQuestionService();
        service.setOriginResolver(new UnaryOperator<String>() {
            @Override public String apply(String sessionKey) {
                return "agent:worker".equals(sessionKey) ? "web:owner" : sessionKey;
            }
        });

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<List<UserQuestionService.Answer>> pending = pool.submit(() ->
                    service.ask("agent:worker", null, "team-flow", "Worker", List.of(question("怎么选？", false)), null));

            UserQuestionService.PendingQuestion asked = awaitPending(service);
            assertEquals("agent:worker", asked.sessionKey, "发起会话保持成员会话");
            assertEquals("web:owner", asked.originSessionKey, "作答人应解析为发起人");
            assertTrue(asked.isDelegated());
            assertEquals("team-flow", asked.teamId);

            assertTrue(service.getPendingFor("web:owner").size() == 1, "发起人应看到该问询");
            assertTrue(service.getPendingFor("web:other").isEmpty(), "其他人不应看到别人的问询");

            service.answer(asked.id, List.of(new UserQuestionService.Answer(List.of("选项B"), "")));
            pending.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("答案补齐：题数与作答数不一致时按未作答补齐，题干不会错位")
    void answer_padsMissingAnswers() throws Exception {
        UserQuestionService service = new UserQuestionService();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<List<UserQuestionService.Answer>> pending = pool.submit(() -> service.ask(
                    "web:s1", null, "", "",
                    List.of(question("第一题", false), question("第二题", false)), null));

            UserQuestionService.PendingQuestion asked = awaitPending(service);
            // 只答第一题
            service.answer(asked.id, List.of(new UserQuestionService.Answer(List.of("选项A"), "")));

            List<UserQuestionService.Answer> answers = pending.get(5, TimeUnit.SECONDS);
            assertEquals(2, answers.size(), "应补齐到与题目数量一致");
            assertEquals(List.of("选项A"), answers.get(0).selected());
            assertTrue(answers.get(1).isEmpty(), "未作答的题应为空答案");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("多选去重：重复勾选同一选项只保留一次")
    void answer_deduplicatesSelections() throws Exception {
        UserQuestionService service = new UserQuestionService();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<List<UserQuestionService.Answer>> pending = pool.submit(
                    () -> service.ask("web:s1", null, "", "", List.of(question("多选", true)), null));

            UserQuestionService.PendingQuestion asked = awaitPending(service);
            service.answer(asked.id, List.of(new UserQuestionService.Answer(
                    List.of("选项A", "选项B", "选项A"), "")));

            List<UserQuestionService.Answer> answers = pending.get(5, TimeUnit.SECONDS);
            assertEquals(List.of("选项A", "选项B"), answers.get(0).selected());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("作答幂等：对同一问询重复提交只有第一次生效")
    void answer_isIdempotent() throws Exception {
        UserQuestionService service = new UserQuestionService();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<List<UserQuestionService.Answer>> pending = pool.submit(
                    () -> service.ask("web:s1", null, "", "", List.of(question("在吗？", false)), null));

            UserQuestionService.PendingQuestion asked = awaitPending(service);
            assertTrue(service.answer(asked.id, List.of(new UserQuestionService.Answer(List.of("选项A"), ""))));
            assertFalse(service.answer(asked.id, List.of(new UserQuestionService.Answer(List.of("选项B"), ""))),
                    "已作答的问询再次提交应返回 false");

            assertEquals(List.of("选项A"), pending.get(5, TimeUnit.SECONDS).get(0).selected());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("边界：空题目列表直接返回，不产生待作答项")
    void ask_emptyQuestionsReturnsImmediately() {
        UserQuestionService service = new UserQuestionService();

        assertTrue(service.ask("web:s1", null, "", "", List.of(), null).isEmpty());
        assertTrue(service.ask("web:s1", null, "", "", null, null).isEmpty());
        assertTrue(service.getPending().isEmpty());
    }

    @Test
    @DisplayName("边界：未知 id 作答返回 false，null 安全")
    void answer_unknownIdReturnsFalse() {
        UserQuestionService service = new UserQuestionService();

        assertFalse(service.answer("nope", List.of()));
        assertFalse(service.answer(null, List.of()));
        assertFalse(service.dismiss("nope"));
    }
}
