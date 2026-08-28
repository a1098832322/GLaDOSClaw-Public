package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.providers.Message;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ContextBudgetPlannerTest {
    @Test
    void reservesOutputAndDropsOldestHistoryBeforeRequest() {
        List<Message> messages = List.of(
                Message.system("s".repeat(80)),
                Message.user("old".repeat(80)),
                Message.assistant("answer".repeat(80)),
                Message.user("latest".repeat(20)));

        ContextBudgetPlanner.Plan plan = ContextBudgetPlanner.plan(messages, 100, 40);

        assertEquals(100, plan.contextWindow());
        assertEquals(40, plan.reservedOutput());
        assertTrue(plan.estimatedInputTokens() <= plan.inputBudget());
        assertTrue(plan.droppedMessages() > 0);
        assertTrue(plan.messages().stream().anyMatch(m -> "system".equals(m.getRole())));
        assertEquals("user", plan.messages().get(plan.messages().size() - 1).getRole());
    }

    @Test
    void contextWindowInfoDistinguishesConfiguredAndFallbackValues() {
        assertEquals("configured", ContextWindowInfo.Source.CONFIGURED.wireValue());
        assertEquals("fallback", new ContextWindowInfo(0, null).source().wireValue());
        assertTrue(new ContextWindowInfo(0, null).tokens() > 0);
    }

    @Test
    void capsMandatoryContentWhenItExceedsTheInputBudget() {
        ContextBudgetPlanner.Plan plan = ContextBudgetPlanner.plan(
                List.of(Message.system("s".repeat(1_000)), Message.user("u".repeat(1_000))), 40, 20);

        assertTrue(plan.estimatedInputTokens() <= plan.inputBudget());
        assertTrue(plan.messages().stream().mapToInt(ContextBudgetPlanner::estimateTokens).sum()
                <= plan.inputBudget());
    }

    @Test
    void dropsImagesThatDoNotFitTheReservedInputBudget() {
        ContextBudgetPlanner.Plan plan = ContextBudgetPlanner.plan(
                List.of(Message.user("look", List.of("one.png", "two.png"))), 100, 50);

        assertTrue(plan.messages().get(0).getImages() == null || plan.messages().get(0).getImages().isEmpty());
        assertTrue(plan.estimatedInputTokens() <= plan.inputBudget());
    }
}
