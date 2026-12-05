package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.runtime.CancellationToken;
import org.junit.jupiter.api.Test;

import java.util.concurrent.FutureTask;

import static org.junit.jupiter.api.Assertions.*;

class MediaGenerationConfirmationServiceTest {
    @Test
    void resolvesOnceAndExposesPromptAndCost() throws Exception {
        MediaGenerationConfirmationService service = new MediaGenerationConfirmationService();
        service.setTimeoutMinutes(1);
        FutureTask<MediaGenerationConfirmationService.Decision> task = new FutureTask<>(() ->
                service.request("web:1", MediaGenerationConfirmationService.MediaKind.IMAGE,
                        "generate_image", "model-a", "一只猫", "预估 ¥1.20", true,
                        "生成 1 张图片", new CancellationToken()));
        Thread thread = new Thread(task);
        thread.start();
        MediaGenerationConfirmationService.PendingConfirmation pending = waitForPending(service);
        assertEquals("一只猫", pending.prompt);
        assertEquals("预估 ¥1.20", pending.cost);
        assertTrue(service.resolve(pending.id, MediaGenerationConfirmationService.Decision.ONCE));
        assertEquals(MediaGenerationConfirmationService.Decision.ONCE, task.get());
        assertTrue(service.getPending().isEmpty());
    }

    @Test
    void sessionGrantOnlyAppliesToSameSessionAndKind() throws Exception {
        MediaGenerationConfirmationService service = new MediaGenerationConfirmationService();
        FutureTask<MediaGenerationConfirmationService.Decision> task = new FutureTask<>(() ->
                service.request("web:1", MediaGenerationConfirmationService.MediaKind.VIDEO,
                        "generate_video", "video-a", "镜头推进", "预估 ¥5.00", true,
                        "生成 5 秒视频", null));
        new Thread(task).start();
        MediaGenerationConfirmationService.PendingConfirmation pending = waitForPending(service);
        assertTrue(service.resolve(pending.id, MediaGenerationConfirmationService.Decision.SESSION));
        assertEquals(MediaGenerationConfirmationService.Decision.SESSION, task.get());

        assertEquals(MediaGenerationConfirmationService.Decision.SESSION, service.request(
                "web:1", MediaGenerationConfirmationService.MediaKind.VIDEO, "generate_video", "video-a",
                "再次生成", "预估 ¥5.00", true, "生成 5 秒视频", null));
        FutureTask<MediaGenerationConfirmationService.Decision> other = new FutureTask<>(() -> service.request(
                "web:2", MediaGenerationConfirmationService.MediaKind.VIDEO, "generate_video", "video-a",
                "另一个会话", "预估 ¥5.00", true, "生成 5 秒视频", null));
        new Thread(other).start();
        MediaGenerationConfirmationService.PendingConfirmation second = waitForPending(service);
        assertTrue(service.resolve(second.id, MediaGenerationConfirmationService.Decision.DENIED));
        assertEquals(MediaGenerationConfirmationService.Decision.DENIED, other.get());
    }

    private static MediaGenerationConfirmationService.PendingConfirmation waitForPending(
            MediaGenerationConfirmationService service) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2000;
        while (System.currentTimeMillis() < deadline) {
            var values = service.getPending();
            if (!values.isEmpty()) return values.iterator().next();
            Thread.sleep(10);
        }
        fail("confirmation was not published");
        return null;
    }
}
