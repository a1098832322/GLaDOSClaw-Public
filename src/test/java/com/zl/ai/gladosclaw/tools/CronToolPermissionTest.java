package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.cron.CronJob;
import com.zl.ai.gladosclaw.cron.CronPermission;
import com.zl.ai.gladosclaw.cron.CronSchedule;
import com.zl.ai.gladosclaw.cron.CronService;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** R-C5：自然语言调整任务权限的安全边界。 */
class CronToolPermissionTest {

    @TempDir Path tempDir;

    private CronService service(AgentSecurityConfig.ApprovalMode global) {
        CronService service = new CronService(tempDir.resolve("jobs.json").toString());
        service.setApprovalModeSupplier(() -> global);
        return service;
    }

    private CronTool tool(CronService service, SecurityApprovalService approvals) {
        CronTool tool = new CronTool(service, (content, sessionKey, channel, chatId) -> "ok", null);
        tool.setInternalApprovalContext(approvals, approvals == null ? null : "session-1", null);
        return tool;
    }

    private CronJob add(CronService service, String name) {
        return service.addJob(name, CronSchedule.every(60_000), "run", "cli", "direct");
    }

    private Map<String, Object> request(CronJob job, String mode) {
        Map<String, Object> args = new HashMap<>();
        args.put("action", "permission");
        args.put("job_id", job.getId());
        args.put("mode", mode);
        args.put("request", "调整任务权限");
        return args;
    }

    @Test
    void tighteningToManualTakesEffectWithoutConfirmation() throws Exception {
        CronService service = service(AgentSecurityConfig.ApprovalMode.FULL_AUTO);
        CronJob job = add(service, "日报");
        SecurityApprovalService approvals = mock(SecurityApprovalService.class);

        String result = tool(service, approvals).execute(request(job, "MANUAL"));

        assertTrue(result.contains("实际生效：MANUAL"), result);
        assertEquals(AgentSecurityConfig.ApprovalMode.MANUAL, service.getJob(job.getId()).getPermission().getMode());
        assertEquals("natural_language", service.getJob(job.getId()).getPermission().getGrantedSource());
        verifyNoInteractions(approvals);
    }

    @Test
    void elevationCardShowsActualModeConstrainedByGlobal() throws Exception {
        CronService service = service(AgentSecurityConfig.ApprovalMode.AUTO);
        CronJob job = add(service, "日报");
        service.setJobPermission(job.getId(), new CronPermission(
                AgentSecurityConfig.ApprovalMode.MANUAL, null, "test", "console", 1L, 1), 0);
        SecurityApprovalService approvals = mock(SecurityApprovalService.class);
        when(approvals.getApprovalMode()).thenReturn(AgentSecurityConfig.ApprovalMode.AUTO);
        when(approvals.requestOperation(any(), any(), any(), anyString(), anyString(), anyString(),
                anyString(), any(), anyString()))
                .thenReturn(SecurityApprovalService.ApprovalDecision.APPROVED_ONCE);

        String result = tool(service, approvals).execute(request(job, "FULL_AUTO"));

        ArgumentCaptor<String> justification = ArgumentCaptor.forClass(String.class);
        verify(approvals).requestOperation(eq("session-1"), isNull(), any(),
                justification.capture(), anyString(), anyString(), anyString(), any(), anyString());
        assertTrue(justification.getValue().contains("任务名：日报"), justification.getValue());
        assertTrue(justification.getValue().contains("当前生效档位：MANUAL"), justification.getValue());
        assertTrue(justification.getValue().contains("目标档位：FULL_AUTO"), justification.getValue());
        assertTrue(justification.getValue().contains("实际生效档位：AUTO"), justification.getValue());
        assertTrue(result.contains("实际生效：AUTO"), result);
        assertEquals(AgentSecurityConfig.ApprovalMode.FULL_AUTO,
                service.getJob(job.getId()).getPermission().getMode());
    }

    @Test
    void deniedElevationDoesNotChangePermission() throws Exception {
        CronService service = service(AgentSecurityConfig.ApprovalMode.FULL_AUTO);
        CronJob job = add(service, "日报");
        service.setJobPermission(job.getId(), new CronPermission(
                AgentSecurityConfig.ApprovalMode.MANUAL, null, "test", "console", 1L, 1), 0);
        SecurityApprovalService approvals = mock(SecurityApprovalService.class);
        when(approvals.getApprovalMode()).thenReturn(AgentSecurityConfig.ApprovalMode.FULL_AUTO);
        when(approvals.requestOperation(any(), any(), any(), anyString(), anyString(), anyString(),
                anyString(), any(), anyString()))
                .thenReturn(SecurityApprovalService.ApprovalDecision.DENIED);

        String result = tool(service, approvals).execute(request(job, "FULL_AUTO"));

        assertTrue(result.contains("权限提权未获批准"), result);
        assertEquals(AgentSecurityConfig.ApprovalMode.MANUAL, service.getJob(job.getId()).getPermission().getMode());
        assertEquals(1, service.getJob(job.getId()).getPermission().getRevision());
    }

    @Test
    void timedGrantPersistsExpiryAndRestoresDefaultWithoutElevation() throws Exception {
        CronService service = service(AgentSecurityConfig.ApprovalMode.AUTO);
        CronJob job = add(service, "巡检");
        SecurityApprovalService approvals = mock(SecurityApprovalService.class);
        when(approvals.getApprovalMode()).thenReturn(AgentSecurityConfig.ApprovalMode.FULL_AUTO);
        when(approvals.requestOperation(any(), any(), any(), anyString(), anyString(), anyString(),
                anyString(), any(), anyString()))
                .thenReturn(SecurityApprovalService.ApprovalDecision.APPROVED_ONCE);
        Map<String, Object> grant = request(job, "AUTO");
        grant.put("duration_seconds", 7200);
        grant.put("request", "给这个任务授权 2 小时，之后恢复");
        long before = System.currentTimeMillis();

        String result = tool(service, approvals).execute(grant);

        CronPermission permission = service.getJob(job.getId()).getPermission();
        assertNotNull(permission.getExpiresAtMs());
        assertTrue(permission.getExpiresAtMs() >= before + 7_200_000L);
        assertTrue(result.contains("到期时间"), result);

        Map<String, Object> reset = new HashMap<>();
        reset.put("action", "permission");
        reset.put("job_id", job.getId());
        reset.put("reset", true);
        reset.put("request", "把巡检任务的权限改回默认");
        String resetResult = tool(service, null).execute(reset);
        assertTrue(resetResult.contains("恢复继承全局默认"), resetResult);
        assertNull(service.getJob(job.getId()).getPermission());
    }

    @Test
    void ambiguousNameListsCandidatesAndNeverGuesses() throws Exception {
        CronService service = service(AgentSecurityConfig.ApprovalMode.AUTO);
        CronJob first = add(service, "每日报告");
        CronJob second = add(service, "每日报告");
        SecurityApprovalService approvals = mock(SecurityApprovalService.class);
        Map<String, Object> args = new HashMap<>();
        args.put("action", "permission");
        args.put("job_name", "每日报告");
        args.put("mode", "MANUAL");
        args.put("request", "把每日报告任务收紧成需要确认");

        String result = tool(service, approvals).execute(args);

        assertTrue(result.contains("匹配到多个任务"), result);
        assertTrue(result.contains(first.getId()), result);
        assertTrue(result.contains(second.getId()), result);
        assertNull(service.getJob(first.getId()).getPermission());
        assertNull(service.getJob(second.getId()).getPermission());
        verifyNoInteractions(approvals);
    }

    @Test
    void missingTargetDoesNotDefaultToOnlyJobAndUnknownModeIsRejected() throws Exception {
        CronService service = service(AgentSecurityConfig.ApprovalMode.AUTO);
        CronJob job = add(service, "唯一任务");
        Map<String, Object> noTarget = new HashMap<>();
        noTarget.put("action", "permission");
        noTarget.put("mode", "MANUAL");
        noTarget.put("request", "把这个任务收紧成需要确认");

        String result = tool(service, null).execute(noTarget);
        assertTrue(result.contains("不得默认选择"), result);
        assertNull(service.getJob(job.getId()).getPermission());

        String invalid = tool(service, null).execute(request(job, "TYPO"));
        assertTrue(invalid.contains("需要明确的 mode"), invalid);
        assertNull(service.getJob(job.getId()).getPermission());
    }
}
