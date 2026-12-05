package com.zl.ai.gladosclaw.cron;

import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R-C1（超时）、R-C2（重试退避）、R-C3（运行历史环）、R-C4（任务级权限）、
 * R-C7（手动运行）、R-C8（会话归属）、R-C9（权限到期）的安全不变量与功能测试。
 */
class CronServiceEnhancementTest {

    @TempDir
    Path tempDir;

    private CronService service(Path storeFile, CronService.JobHandler handler) {
        CronService svc = new CronService(storeFile.toString(), handler);
        svc.setApprovalModeSupplier(() -> AgentSecurityConfig.ApprovalMode.AUTO);
        return svc;
    }

    @Test
    void timeoutClampsToAllowedRange() {
        CronJob job = new CronJob();
        job.setTimeoutMs(200L); // 低于 1 分钟下限 → 收敛到下限
        assertEquals(CronJob.MIN_TIMEOUT_MS, job.effectiveTimeoutMs());
        job.setTimeoutMs(10 * 60 * 60 * 1000L); // 超过 2 小时上限 → 收敛到上限
        assertEquals(CronJob.MAX_TIMEOUT_MS, job.effectiveTimeoutMs());
        job.setTimeoutMs(5 * 60 * 1000L); // 合法区间
        assertEquals(5 * 60 * 1000L, job.effectiveTimeoutMs());
        // 未设置 → 默认 10 分钟。
        assertEquals(CronJob.DEFAULT_TIMEOUT_MS, new CronJob().effectiveTimeoutMs());
    }

    @Test
    void retryBackoffClampsToMaximum() {
        CronJob job = new CronJob();
        job.setRetryBackoffMs(10L);
        assertEquals(10L, job.effectiveRetryBackoffMs());
        job.setRetryBackoffMs(2L * 60 * 60 * 1000L); // 超过 30 分钟上限
        assertEquals(CronJob.MAX_RETRY_BACKOFF_MS, job.effectiveRetryBackoffMs());
        job.setMaxRetries(100); // 超过上限
        assertEquals(10, job.effectiveMaxRetries());
    }

    @Test
    void failedRunRetriesThenSucceeds() throws Exception {
        Path store = tempDir.resolve("retry.json");
        AtomicInteger attempts = new AtomicInteger();
        CronService svc = service(store, job -> {
            if (attempts.incrementAndGet() < 2) throw new RuntimeException("transient");
            return null;
        });
        CronJob job = svc.addJob("retry", CronSchedule.every(60_000), "r", "cli", "direct");
        svc.start();
        // start() 会 loadStore() 重新从磁盘加载，故在 start 之后用 updateJob 持久化重试参数。
        svc.updateJob(job.getId(), j -> {
            j.setMaxRetries(2);
            j.setRetryBackoffMs(10L);
        });
        // 手动触发，绕过调度时序。
        assertNull(svc.runNow(job.getId()));
        long deadline = System.currentTimeMillis() + 8_000;
        while (System.currentTimeMillis() < deadline && "RUNNING".equals(svc.getJob(job.getId()).getState().getLastStatus())) {
            Thread.sleep(50);
        }
        CronJob finalJob = svc.getJob(job.getId());
        assertEquals("ok", finalJob.getState().getLastStatus(),
                finalJob.getState().getLastError() + " attempts=" + attempts.get());
        assertEquals(2, attempts.get());
        svc.stop();
    }

    @Test
    void runHistoryIsPersistedAndCappedAtTwenty() throws Exception {
        Path store = tempDir.resolve("history.json");
        AtomicInteger count = new AtomicInteger();
        CronService svc = service(store, job -> { count.incrementAndGet(); return null; });
        // 直接向状态写入 25 条记录验证环形淘汰。
        CronJob job = svc.addJob("h", CronSchedule.every(60_000), "h", "cli", "direct");
        CronJobState state = job.getState();
        for (int i = 0; i < 25; i++) {
            state.addRun(new RunRecord("r" + i, i, i, i % 3 == 0 ? "error" : "ok",
                    i % 3 == 0 ? "e" : null, "", "AUTO", "PARTIAL", "global"));
        }
        assertEquals(20, state.getRuns().size());
        assertEquals("r5", state.getRuns().get(0).getRunId(), "最旧的应被淘汰，保留最近 20 条");
        assertEquals("r24", state.getRuns().get(19).getRunId());
        svc.stop();
    }

    @Test
    void taskPermissionCanOnlyTightenGlobal() {
        Path store = tempDir.resolve("perm.json");
        CronService svc = service(store, null);
        svc.setApprovalModeSupplier(() -> AgentSecurityConfig.ApprovalMode.AUTO);
        CronJob job = svc.addJob("p", CronSchedule.every(60_000), "p", "cli", "direct");
        // 任务申请 FULL_AUTO，全局 AUTO → 生效 AUTO（只能收紧）。
        job.setPermission(new CronPermission(AgentSecurityConfig.ApprovalMode.FULL_AUTO, null, "u", "console", 0L, 1));
        CronService.EffectivePermission eff = svc.effectivePermission(job);
        assertEquals(AgentSecurityConfig.ApprovalMode.AUTO, eff.effectiveMode());
        assertEquals(AgentSecurityConfig.ApprovalMode.FULL_AUTO, eff.requestedMode());
        // 任务申请 MANUAL，全局 FULL_AUTO → 生效 MANUAL（收紧方向有效）。
        svc.setApprovalModeSupplier(() -> AgentSecurityConfig.ApprovalMode.FULL_AUTO);
        job.setPermission(new CronPermission(AgentSecurityConfig.ApprovalMode.MANUAL, null, "u", "console", 0L, 2));
        assertEquals(AgentSecurityConfig.ApprovalMode.MANUAL, svc.effectivePermission(job).effectiveMode());
        // 无 permission → 完全继承全局。
        job.setPermission(null);
        assertEquals(AgentSecurityConfig.ApprovalMode.FULL_AUTO, svc.effectivePermission(job).effectiveMode());
    }

    @Test
    void permissionCeilingCapsTaskMode() {
        Path store = tempDir.resolve("ceiling.json");
        CronService svc = service(store, null);
        svc.setApprovalModeSupplier(() -> AgentSecurityConfig.ApprovalMode.FULL_AUTO);
        svc.setPermissionCeilingSupplier(() -> AgentSecurityConfig.ApprovalMode.AUTO);
        CronJob job = svc.addJob("c", CronSchedule.every(60_000), "c", "cli", "direct");
        job.setPermission(new CronPermission(AgentSecurityConfig.ApprovalMode.FULL_AUTO, null, "u", "console", 0L, 1));
        assertEquals(AgentSecurityConfig.ApprovalMode.AUTO, svc.effectivePermission(job).effectiveMode());
    }

    @Test
    void expiredPermissionRevertsToGlobal() {
        Path store = tempDir.resolve("expiry.json");
        CronService svc = service(store, null);
        svc.setApprovalModeSupplier(() -> AgentSecurityConfig.ApprovalMode.AUTO);
        CronJob job = svc.addJob("e", CronSchedule.every(60_000), "e", "cli", "direct");
        job.setPermission(new CronPermission(AgentSecurityConfig.ApprovalMode.MANUAL,
                System.currentTimeMillis() - 1000, "u", "natural_language", 0L, 1));
        CronService.EffectivePermission eff = svc.effectivePermission(job);
        assertEquals(AgentSecurityConfig.ApprovalMode.AUTO, eff.effectiveMode());
        assertEquals("global", eff.source());
    }

    @Test
    void oldJobsWithoutPermissionRemainNullAndInheritGlobal() throws Exception {
        // 兼容性：老 jobs.json 无 permission 字段，反序列化后 permission == null。
        CronJob job = new CronJob();
        assertNull(job.getPermission());
        CronPayload payload = new CronPayload("m", "cli", "direct");
        assertEquals("fresh", payload.effectiveThreadMode());
        assertTrue(job.getState().getRuns().isEmpty());
    }

    @Test
    void runNowReturnsConflictWhenLeaseActive() {
        Path store = tempDir.resolve("run.json");
        CronService svc = service(store, job -> null);
        CronJob job = svc.addJob("r", CronSchedule.every(60_000), "r", "cli", "direct");
        job.getState().setLastStatus("RUNNING");
        job.getState().setLeaseExpiresAtMs(System.currentTimeMillis() + 60_000);
        String conflict = svc.runNow(job.getId());
        assertTrue(conflict.contains("运行中"), conflict);
    }
}
