package com.zl.ai.gladosclaw.runtime;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CancellationTokenTest {

    @Test
    void notifiesAllChildrenOnceWhenParentIsCancelled() {
        CancellationToken token = new CancellationToken();
        AtomicInteger notifications = new AtomicInteger();
        token.onCancel(notifications::incrementAndGet);
        token.onCancel(notifications::incrementAndGet);

        assertTrue(token.cancel());
        assertEquals(2, notifications.get());
        assertEquals(false, token.cancel());
        assertEquals(2, notifications.get());
    }

    @Test
    void immediatelyNotifiesLateChild() {
        CancellationToken token = new CancellationToken();
        AtomicInteger notifications = new AtomicInteger();

        token.cancel();
        token.onCancel(notifications::incrementAndGet);

        assertEquals(1, notifications.get());
    }
}
