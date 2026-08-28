package com.zl.ai.gladosclaw.session;

import com.zl.ai.gladosclaw.providers.Message;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class SessionSnapshotTest {
    @Test
    void exposesImmutableMessageAndToolRecordSnapshots() {
        Session session = new Session("snapshot");
        session.addFullMessage(Message.user("hello"));

        assertThrows(UnsupportedOperationException.class,
                () -> session.getMessages().add(Message.assistant("unexpected")));
        assertEquals(1, session.getHistory().size());
        assertThrows(UnsupportedOperationException.class,
                () -> session.getToolCallRecords().add(new ToolCallRecord()));
    }

    @Test
    void concurrentReadsSeeCoherentSnapshots() throws Exception {
        Session session = new Session("parallel");
        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread writer = new Thread(() -> {
            try {
                start.await();
                for (int i = 0; i < 1_000; i++) session.addMessage("user", "m" + i);
            } catch (Throwable t) { failure.set(t); }
        });
        Thread reader = new Thread(() -> {
            try {
                start.await();
                for (int i = 0; i < 1_000; i++) List.copyOf(session.getMessages());
            } catch (Throwable t) { failure.set(t); }
        });
        writer.start(); reader.start(); start.countDown(); writer.join(); reader.join();

        assertNull(failure.get());
        assertEquals(1_000, session.getHistory().size());
    }
}
