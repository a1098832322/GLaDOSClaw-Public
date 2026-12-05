package com.zl.ai.gladosclaw.providers.imagetask;

import com.zl.ai.gladosclaw.runtime.CancellationToken;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 异步生图全局资源闸门（需求 §9.3）：有界并发饱和/释放、取消唤醒、
 * 同一任务单活动轮询者。
 */
@DisplayName("异步生图资源闸门")
class ImageTaskGateTest {

    @Test
    @DisplayName("闸门饱和时阻塞新任务，槽位释放后放行")
    void saturatedGateBlocksAcquireUntilReleased() throws Exception {
        ImageTaskGate gate = new ImageTaskGate(1);
        ImageTaskGate.Handle handle = gate.acquire(null);
        assertEquals(0, gate.availablePermits(), "槽位应被占用");

        AtomicInteger acquired = new AtomicInteger();
        Thread waiter = new Thread(() -> {
            try {
                gate.acquire(null);
                acquired.incrementAndGet();
            } catch (InterruptedException ignored) {
                // 测试结束路径
            }
        });
        waiter.start();
        waiter.join(300);
        assertEquals(0, acquired.get(), "闸门饱和时不得放行新任务");

        handle.close();
        waiter.join(5_000);
        assertEquals(1, acquired.get(), "槽位释放后等待任务应获得槽位");
        assertFalse(waiter.isAlive(), "等待线程应已结束");
    }

    @Test
    @DisplayName("取消令牌立即唤醒阻塞等待的获取者")
    void cancelWakesBlockedAcquire() throws Exception {
        ImageTaskGate gate = new ImageTaskGate(1);
        ImageTaskGate.Handle handle = gate.acquire(null);

        CancellationToken token = new CancellationToken();
        AtomicBoolean interrupted = new AtomicBoolean();
        Thread waiter = new Thread(() -> {
            try {
                gate.acquire(token);
            } catch (InterruptedException e) {
                interrupted.set(true);
            }
        });
        waiter.start();
        waiter.join(300);
        assertFalse(interrupted.get(), "未取消前应仍在等待");

        token.cancel();
        waiter.join(5_000);
        assertTrue(interrupted.get(), "取消必须立即唤醒阻塞等待的获取者");
        assertFalse(waiter.isAlive());
        handle.close();
    }

    @Test
    @DisplayName("同一任务 ID 只允许单个活动轮询者，结束后可重新登记")
    void sameTaskIdAcceptsSingleActivePoller() {
        ImageTaskGate gate = new ImageTaskGate(2);
        assertTrue(gate.tryRegisterTask("task-1"));
        assertFalse(gate.tryRegisterTask("task-1"), "同一任务不得有第二个活动轮询者（需求 §9.3）");
        assertTrue(gate.tryRegisterTask("task-2"), "不同任务互不影响");
        assertEquals(2, gate.activeTaskCount());

        gate.releaseTask("task-1");
        assertEquals(1, gate.activeTaskCount());
        assertTrue(gate.tryRegisterTask("task-1"), "轮询结束后任务 ID 应可重新登记");
    }

    @Test
    @DisplayName("空或空白任务 ID 拒绝登记")
    void invalidTaskIdRejected() {
        ImageTaskGate gate = new ImageTaskGate(2);
        assertFalse(gate.tryRegisterTask(null));
        assertFalse(gate.tryRegisterTask(" "));
        assertFalse(gate.tryRegisterTask(""));
        assertEquals(0, gate.activeTaskCount());
    }
}
