package com.zl.ai.gladosclaw.collaboration.strategy;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.*;

class DiscussionStrategyVoteTest {
    @Test
    void onlyStrictJsonVoteIsAccepted() throws Exception {
        Method method = DiscussionStrategy.class.getDeclaredMethod("extractVote", String.class);
        method.setAccessible(true);
        assertEquals("方案A", method.invoke(new DiscussionStrategy(), "{\"vote\":\"方案A\"}"));
        assertNull(method.invoke(new DiscussionStrategy(), "[投票:方案A]"));
        assertNull(method.invoke(new DiscussionStrategy(), "{\"vote\":\"A\",\"reason\":\"x\"}"));
    }
}
