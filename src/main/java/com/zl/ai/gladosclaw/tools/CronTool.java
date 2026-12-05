package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.bus.MessageBus;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.cron.CronJob;
import com.zl.ai.gladosclaw.cron.CronPermission;
import com.zl.ai.gladosclaw.cron.CronSchedule;
import com.zl.ai.gladosclaw.cron.CronService;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.security.OperationApproval;
import com.zl.ai.gladosclaw.security.OperationDescriptor;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.util.StringUtils;
import lombok.RequiredArgsConstructor;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 定时任务工具，调度提醒和任务。
 * 
 * 允许 Agent 创建、管理和执行定时任务，这是系统自动化能力的核心工具。
 * 
 * 核心功能：
 * - 任务调度：使用标准 cron 表达式创建定时任务
 * - 任务管理：支持列出、启用、禁用、删除任务
 * - 消息发送：定时任务触发时自动发送消息到指定通道
 * - 灵活执行：支持立即执行或延迟执行任务
 * 
 * 支持的操作：
 * - add：添加新任务（指定 cron 表达式、消息内容、目标通道）
 * - list：列出所有已调度的任务
 * - remove：删除指定任务
 * - enable/disable：启用或禁用任务
 * 
 * 设计特点：
 * - 与 CronService 紧密集成
 * - 支持多通道消息发送
 * - 提供友好的错误处理和用户反馈
 * - 任务状态持久化存储
 * 
 * 使用场景：
 * - 设置每日提醒（如"每天早上9点提醒喝水"）
 * - 定期执行系统维护任务
 * - 创建周期性通知
 * - 自动化日常工作任务
 */
@RequiredArgsConstructor
public class CronTool implements Tool, ToolContextAware, InternalApprovalAware {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("tools.cron");

    private static final int MESSAGE_PREVIEW_LENGTH = 30;  // 任务名称预览长度
    private static final String DEFAULT_CHANNEL = "cli";   // 默认通道
    private static final String DEFAULT_CHAT_ID = "direct";// 默认聊天 ID

    private final CronService cronService;   // 定时任务服务
    private final JobExecutor executor;      // 任务执行器
    private final MessageBus msgBus;         // 消息总线

    private final ThreadLocal<String> channel = ThreadLocal.withInitial(() -> "");
    private final ThreadLocal<String> chatId = ThreadLocal.withInitial(() -> "");
    private volatile SecurityApprovalService approvalService;
    private final ThreadLocal<String> approvalSessionKey = new ThreadLocal<>();
    private final ThreadLocal<AgentExecutionContext> approvalContext = new ThreadLocal<>();

    /**
     * 通过 Agent 执行任务的接口。
     * 
     * 定义了定时任务执行器需要实现的方法，
     * 用于将定时任务的结果通过 Agent 处理并发送。
     */
    public interface JobExecutor {
        String processDirectWithChannel(String content, String sessionKey, String channel, String chatId) throws Exception;

        default String processDirectWithChannel(String content, String sessionKey, String channel,
                                                String chatId, AgentSecurityConfig.ApprovalMode approvalMode)
                throws Exception {
            return processDirectWithChannel(content, sessionKey, channel, chatId);
        }
    }

    /**
     * 构造定时任务工具。
     * 
     * @param cronService 定时任务服务
     * @param executor 任务执行器
     * @param msgBus 消息总线
     */

    @Override
    public String name() {
        return "cron";
    }

    @Override
    public String description() {
       return "调度提醒和任务。重要：当用户要求被提醒或调度时，" +
               "您必须调用此工具。使用 'at_seconds' 进行一次性提醒（例如，'10分钟后提醒我' → at_seconds=600）。" +
               "仅在重复任务时使用 'every_seconds'（例如，'每2小时' → every_seconds=7200）。" +
               "使用 'cron_expr' 进行复杂的重复调度（例如，'0 9 * * *' 表示每天上午9点）。" +
               "用户用自然语言调整任务权限时使用 action=permission：授予全自动对应 mode=FULL_AUTO，" +
               "需要确认对应 MANUAL，范围内自治对应 AUTO；限时授权同时传 duration_seconds；" +
               "改回默认传 reset=true。必须从对话中解析出明确的 job_id 或 job_name，并传 request=用户原话；" +
               "不得因为只有一个任务就省略目标，名称有多个匹配时让用户从候选中选择。";
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> params = new HashMap<>();
        params.put("type", "object");

        Map<String, Object> properties = new HashMap<>();

        Map<String, Object> action = new HashMap<>();
        action.put("type", "string");
        action.put("enum", List.of("add", "list", "remove", "enable", "disable", "run", "permission"));
        action.put("description", "要执行的操作。调度提醒/任务用 add；自然语言调整任务权限用 permission。");
        properties.put("action", action);

        Map<String, Object> message = new HashMap<>();
        message.put("type", "string");
        message.put("description", "触发时显示的提醒/任务消息（add 操作必需）");
        properties.put("message", message);

        Map<String, Object> atSeconds = new HashMap<>();
        atSeconds.put("type", "integer");
        atSeconds.put("description", "一次性提醒：从现在起多少秒后触发（例如，600表示10分钟后）。" +
                                     "用于一次性提醒，如 '10分钟后提醒我'。");
        properties.put("at_seconds", atSeconds);

        Map<String, Object> everySeconds = new HashMap<>();
        everySeconds.put("type", "integer");
        everySeconds.put("description", "重复间隔（秒）（例如，3600表示每小时）。" +
                                        "仅用于重复任务，如 '每2小时' 或 '每天提醒'。");
        properties.put("every_seconds", everySeconds);

        Map<String, Object> cronExpr = new HashMap<>();
        cronExpr.put("type", "string");
        cronExpr.put("description", "用于复杂重复调度的 Cron 表达式（例如，'0 9 * * *' 表示每天上午9点）。" +
                                    "用于复杂的重复调度。");
        properties.put("cron_expr", cronExpr);

        Map<String, Object> jobId = new HashMap<>();
        jobId.put("type", "string");
        jobId.put("description", "任务 ID（用于 remove/enable/disable/run/permission；与 job_name 二选一）");
        properties.put("job_id", jobId);

        Map<String, Object> jobName = new HashMap<>();
        jobName.put("type", "string");
        jobName.put("description", "任务名称（permission 使用；优先精确匹配，多个候选时必须让用户选择）");
        properties.put("job_name", jobName);

        Map<String, Object> mode = new HashMap<>();
        mode.put("type", "string");
        mode.put("enum", List.of("MANUAL", "AUTO", "FULL_AUTO"));
        mode.put("description", "permission 的目标档位；reset=true 时不要传");
        properties.put("mode", mode);

        Map<String, Object> durationSeconds = new HashMap<>();
        durationSeconds.put("type", "integer");
        durationSeconds.put("minimum", 1);
        durationSeconds.put("description", "permission 的限时授权秒数，例如 2 小时传 7200；到期自动恢复全局策略");
        properties.put("duration_seconds", durationSeconds);

        Map<String, Object> reset = new HashMap<>();
        reset.put("type", "boolean");
        reset.put("description", "permission 专用：true 表示删除任务级权限并恢复继承全局默认");
        properties.put("reset", reset);

        Map<String, Object> request = new HashMap<>();
        request.put("type", "string");
        request.put("description", "permission 专用：用户原始自然语言表述，用于审计（最多记录 200 字）");
        properties.put("request", request);

        params.put("properties", properties);
        params.put("required", new String[]{"action"});

        return params;
    }

    /**
     * 设置上下文
     */
    public void setContext(String channel, String chatId) {
        this.channel.set(channel != null ? channel : "");
        this.chatId.set(chatId != null ? chatId : "");
    }

    @Override
    public void setChannelContext(String channel, String chatId) {
        setContext(channel, chatId);
    }

    @Override
    public void clearChannelContext() {
        channel.remove();
        chatId.remove();
    }

    @Override
    public void setInternalApprovalContext(SecurityApprovalService service, String sessionKey,
                                           AgentExecutionContext context) {
        this.approvalService = service;
        if (sessionKey == null) approvalSessionKey.remove(); else approvalSessionKey.set(sessionKey);
        if (context == null) approvalContext.remove(); else approvalContext.set(context);
    }

    @Override
    public void clearInternalApprovalContext() {
        approvalSessionKey.remove();
        approvalContext.remove();
    }

    @Override
    public String execute(Map<String, Object> args) throws ToolException {
        String action = (String) args.get("action");
        if (action == null) {
            return "错误: 操作参数是必需的";
        }

        return switch (action) {
            case "add" -> addJob(args);
            case "list" -> listJobs();
            case "remove" -> removeJob(args);
            case "enable" -> enableJob(args, true);
            case "disable" -> enableJob(args, false);
            case "run" -> runJob(args);
            case "permission" -> changePermission(args);
            default -> "错误: 未知操作: " + action;
        };
    }

    /**
     * 添加定时任务。
     * 
     * @param args 参数映射，必须包含 message 和调度参数
     * @return 添加结果信息
     */
    private String addJob(Map<String, Object> args) {
        // 验证上下文
        if (channel.get().isEmpty() || chatId.get().isEmpty()) {
            return "错误: 无会话上下文（通道/聊天ID未设置）。请在活跃对话中使用此工具。";
        }

        // 验证消息参数
        String message = (String) args.get("message");
        if (message == null || message.isEmpty()) {
            return "错误: add 操作需要 message 参数";
        }

        // 解析调度类型
        CronSchedule schedule = parseSchedule(args);
        if (schedule == null) {
            return "错误: 必须提供 at_seconds、every_seconds 或 cron_expr 之一";
        }

        // 创建任务
        String messagePreview = StringUtils.truncate(message, MESSAGE_PREVIEW_LENGTH);
        CronJob job = cronService.addJob(messagePreview, schedule, message, channel.get(), chatId.get());

        logger.info("Added cron job", Map.of(
                "job_id", job.getId(),
                "name", messagePreview,
                "kind", schedule.getKind()
        ));

        return "Created job '" + job.getName() + "' (id: " + job.getId() + ")";
    }

    /**
     * 解析调度参数。
     * 
     * @param args 参数映射
     * @return 调度对象，如果参数不合法返回 null
     */
    private CronSchedule parseSchedule(Map<String, Object> args) {
        Number atSeconds = (Number) args.get("at_seconds");
        Number everySeconds = (Number) args.get("every_seconds");
        String cronExpr = (String) args.get("cron_expr");

        if (atSeconds != null) {
            long atMs = System.currentTimeMillis() + atSeconds.longValue() * 1000;
            return CronSchedule.at(atMs);
        } else if (everySeconds != null) {
            long everyMs = everySeconds.longValue() * 1000;
            return CronSchedule.every(everyMs);
        } else if (cronExpr != null && !cronExpr.isEmpty()) {
            return CronSchedule.cron(cronExpr);
        }

        return null;
    }

    /**
     * 列出所有定时任务。
     * 
     * @return 任务列表的格式化字符串
     */
    private String listJobs() {
        List<CronJob> jobs = cronService.listJobs(false);

        if (jobs.isEmpty()) {
            return "No scheduled jobs.";
        }

        StringBuilder result = new StringBuilder("Scheduled jobs:\n");
        for (CronJob j : jobs) {
            String scheduleInfo = formatScheduleInfo(j.getSchedule());
            long success = j.getState().successCount();
            long failure = j.getState().failureCount();
            result.append("- ").append(j.getName())
                  .append(" (id: ").append(j.getId())
                  .append(", ").append(scheduleInfo)
                  .append(", 成功 ").append(success)
                  .append(" / 失败 ").append(failure)
                  .append(")\n");
        }

        return result.toString();
    }

    /**
     * 格式化调度信息。
     * 
     * @param schedule 调度对象
     * @return 格式化的调度描述
     */
    private String formatScheduleInfo(CronSchedule schedule) {
        return switch (schedule.getKind()) {
            case EVERY -> schedule.getEveryMs() != null 
                    ? "every " + (schedule.getEveryMs() / 1000) + "s"
                    : "unknown";
            case CRON -> schedule.getExpr();
            case AT -> "one-time";
            default -> "unknown";
        };
    }

    /**
     * 删除定时任务。
     * 
     * @param args 参数映射，必须包含 job_id 字段
     * @return 删除结果信息
     */
    private String removeJob(Map<String, Object> args) {
        String jobId = (String) args.get("job_id");
        if (jobId == null || jobId.isEmpty()) {
            return "Error: job_id is required for remove";
        }

        return cronService.removeJob(jobId) 
                ? "Removed job " + jobId
                : "Job " + jobId + " not found";
    }

    /**
     * 启用或禁用定时任务。
     * 
     * @param args 参数映射，必须包含 job_id 字段
     * @param enable true 表示启用，false 表示禁用
     * @return 操作结果信息
     */
    private String enableJob(Map<String, Object> args, boolean enable) {
        String jobId = (String) args.get("job_id");
        if (jobId == null || jobId.isEmpty()) {
            return "Error: job_id is required for enable/disable";
        }

        CronJob job = cronService.enableJob(jobId, enable);
        if (job == null) {
            return "Job " + jobId + " not found";
        }

        String status = enable ? "enabled" : "disabled";
        return "Job '" + job.getName() + "' " + status;
    }

    /**
     * 执行定时任务。
     * 
     * 根据任务配置决定是直接发送消息还是通过 Agent 处理。
     * 
     * @param job 要执行的定时任务
     * @return 执行结果
     */
    public String executeJob(CronJob job) {
        String jobChannel = getJobChannel(job);
        String jobChatId = getJobChatId(job);
        return executeJobThroughAgent(job, jobChannel, jobChatId);
    }

    /**
     * 获取任务的通道名称。
     * 
     * @param job 定时任务
     * @return 通道名称，未设置时返回默认值
     */
    private String getJobChannel(CronJob job) {
        String jobChannel = job.getPayload().getChannel();
        return (jobChannel != null && !jobChannel.isEmpty()) ? jobChannel : DEFAULT_CHANNEL;
    }

    /**
     * 获取任务的聊天 ID。
     * 
     * @param job 定时任务
     * @return 聊天 ID，未设置时返回默认值
     */
    private String getJobChatId(CronJob job) {
        String jobChatId = job.getPayload().getTo();
        return (jobChatId != null && !jobChatId.isEmpty()) ? jobChatId : DEFAULT_CHAT_ID;
    }

    /**
     * 自然语言任务权限调整（R-C5）。模型负责把用户表述映射成结构化参数，
     * 这里负责唯一目标、实际生效档位、提权确认与审计等安全边界。
     */
    private String changePermission(Map<String, Object> args) {
        String request = textArg(args, "request");
        if (request.isBlank()) {
            return "错误: permission 需要 request 参数保留用户原始表述，便于审计";
        }
        TargetResolution resolution = resolveTarget(args);
        if (resolution.job() == null) return resolution.message();
        CronJob job = resolution.job();

        boolean reset = Boolean.TRUE.equals(args.get("reset"));
        String rawMode = textArg(args, "mode");
        if (reset && (!rawMode.isBlank() || args.get("duration_seconds") != null)) {
            return "错误: 恢复默认权限时不能同时指定 mode 或 duration_seconds";
        }
        AgentSecurityConfig.ApprovalMode targetMode = null;
        if (!reset) {
            targetMode = parseApprovalMode(rawMode);
            if (targetMode == null) {
                return "错误: permission 需要明确的 mode（MANUAL/AUTO/FULL_AUTO），或 reset=true 恢复默认";
            }
        }

        Long expiresAtMs;
        try {
            expiresAtMs = reset ? null : expiryFrom(args.get("duration_seconds"));
        } catch (IllegalArgumentException e) {
            return "错误: " + e.getMessage();
        }

        CronService.EffectivePermission current = cronService.effectivePermission(job);
        CronService.EffectivePermission target = cronService.previewPermission(job, targetMode);
        if (modeRank(target.effectiveMode()) > modeRank(current.effectiveMode())) {
            String approvalError = confirmPermissionElevation(job, current, targetMode,
                    target.effectiveMode(), expiresAtMs, reset);
            if (approvalError != null) return "错误: 权限提权未获批准，任务权限保持不变（" + approvalError + "）";
        }

        CronPermission existing = job.getPermission();
        // 权限变更与普通任务编辑共享 CronJob.revision，避免权限块 revision
        // 与任务配置 revision 脱节导致并发更新覆盖。CronPermission.revision
        // 仍作为权限块自身的变更序号由 CronService 递增。
        int revision = job.getRevision();
        String oldMode = existing == null || existing.getMode() == null ? "INHERIT" : existing.getMode().name();
        String actor = actorId();
        CronPermission next = reset ? null : new CronPermission(targetMode, expiresAtMs, actor,
                "natural_language", System.currentTimeMillis(), existing == null ? 1 : existing.getRevision() + 1);
        try {
            CronJob updated = cronService.setJobPermission(job.getId(), next, revision);
            if (updated == null) return "错误: 任务 " + job.getId() + " 已不存在，未修改权限";
            job = updated;
        } catch (CronService.RevisionConflictException e) {
            return "错误: 任务权限已被其他操作修改，请重新获取任务后再试";
        }

        AgentSecurityConfig.ApprovalMode effective = cronService.effectivePermission(job).effectiveMode();
        Map<String, Object> audit = new LinkedHashMap<>();
        audit.put("jobId", job.getId());
        audit.put("actor", actor);
        audit.put("source", "natural_language");
        audit.put("oldMode", oldMode);
        audit.put("newMode", reset ? "INHERIT" : targetMode.name());
        audit.put("effectiveMode", effective.name());
        audit.put("expiresAtMs", expiresAtMs);
        audit.put("request", StringUtils.truncate(request, 200));
        logger.info("Cron permission changed by natural language", audit);

        StringBuilder result = new StringBuilder("已更新任务「").append(job.getName()).append("」的权限：")
                .append(reset ? "恢复继承全局默认" : "目标档位 " + targetMode.name())
                .append("；实际生效：").append(effective.name());
        if (expiresAtMs != null) {
            result.append("；到期时间：").append(Instant.ofEpochMilli(expiresAtMs));
        }
        if (!reset && targetMode != effective) {
            result.append("（受全局策略或提权上限限制）");
        }
        return result.toString();
    }

    /** 按 ID 或名称解析唯一任务；缺少目标、未命中和多匹配均不修改任何任务。 */
    private TargetResolution resolveTarget(Map<String, Object> args) {
        String jobId = textArg(args, "job_id");
        String jobName = textArg(args, "job_name");
        if (!jobId.isBlank() && !jobName.isBlank()) {
            return TargetResolution.error("错误: job_id 与 job_name 只能提供一个，请明确唯一任务");
        }
        if (jobId.isBlank() && jobName.isBlank()) {
            return TargetResolution.error("错误: 请提供明确的 job_id 或 job_name；不得默认选择最近或唯一任务");
        }
        List<CronJob> jobs = cronService.listJobs(true);
        if (!jobId.isBlank()) {
            CronJob match = jobs.stream().filter(j -> jobId.equals(j.getId())).findFirst().orElse(null);
            return match == null
                    ? TargetResolution.error("未找到任务 " + jobId + "。\n" + jobSummary(jobs))
                    : TargetResolution.found(match);
        }
        List<CronJob> exact = jobs.stream()
                .filter(j -> jobName.equals(j.getName())).toList();
        List<CronJob> matches = !exact.isEmpty() ? exact : jobs.stream()
                .filter(j -> j.getName() != null
                        && j.getName().toLowerCase(Locale.ROOT).contains(jobName.toLowerCase(Locale.ROOT)))
                .toList();
        if (matches.isEmpty()) {
            return TargetResolution.error("未找到任务 " + jobName + "。\n" + jobSummary(jobs));
        }
        if (matches.size() > 1) {
            return TargetResolution.error("任务名称「" + jobName + "」匹配到多个任务，请选择 job_id 后重试：\n"
                    + jobSummary(matches));
        }
        return TargetResolution.found(matches.get(0));
    }

    private static String jobSummary(List<CronJob> jobs) {
        if (jobs.isEmpty()) return "当前没有定时任务。";
        StringBuilder text = new StringBuilder("任务列表：");
        jobs.stream().limit(10).forEach(j -> text.append("\n- ").append(j.getName())
                .append("（job_id: ").append(j.getId()).append("）"));
        if (jobs.size() > 10) text.append("\n… 其余 ").append(jobs.size() - 10).append(" 个任务未展开");
        return text.toString();
    }

    private String confirmPermissionElevation(CronJob job, CronService.EffectivePermission current,
                                              AgentSecurityConfig.ApprovalMode targetMode,
                                              AgentSecurityConfig.ApprovalMode effectiveMode,
                                              Long expiresAtMs, boolean reset) {
        String sessionKey = approvalSessionKey.get();
        if (approvalService == null || sessionKey == null || sessionKey.isBlank()) {
            return "提权必须二次确认，但当前没有可用的交互审批通道";
        }
        AgentExecutionContext context = approvalContext.get();
        OperationDescriptor operation = OperationDescriptor.builder(name(),
                        OperationDescriptor.OperationKind.TASK_CONTROL)
                .action("permission-grant")
                .write(true)
                .risk(OperationDescriptor.Risk.HIGH)
                .effectScope("cron-permission:" + job.getId())
                .argv(List.of(job.getId(), reset ? "RESET" : targetMode.name(),
                        expiresAtMs == null ? "never" : expiresAtMs.toString()))
                .forceConfirmation(true)
                .authority(context, sessionKey)
                .build();
        String expiry = expiresAtMs == null ? "长期有效（直到再次修改）" : Instant.ofEpochMilli(expiresAtMs).toString();
        String justification = "定时任务权限提权确认\n任务名：" + job.getName()
                + "\n当前生效档位：" + current.effectiveMode().name()
                + "\n目标档位：" + (reset ? "继承全局默认" : targetMode.name())
                + "\n实际生效档位：" + effectiveMode.name()
                + (targetMode != null && targetMode != effectiveMode ? "（受全局策略或提权上限限制）" : "")
                + "\n到期时间：" + expiry;
        return OperationApproval.check(null, approvalService, sessionKey, context, operation,
                justification, "cron permission " + job.getId(), "");
    }

    private static AgentSecurityConfig.ApprovalMode parseApprovalMode(String raw) {
        if (raw == null || raw.isBlank()) return null;
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "MANUAL" -> AgentSecurityConfig.ApprovalMode.MANUAL;
            case "AUTO" -> AgentSecurityConfig.ApprovalMode.AUTO;
            case "FULL_AUTO" -> AgentSecurityConfig.ApprovalMode.FULL_AUTO;
            default -> null;
        };
    }

    private static Long expiryFrom(Object raw) {
        if (raw == null) return null;
        if (!(raw instanceof Number number)) throw new IllegalArgumentException("duration_seconds 必须是整数秒数");
        long seconds = number.longValue();
        if (seconds <= 0 || number.doubleValue() != seconds) {
            throw new IllegalArgumentException("duration_seconds 必须是大于 0 的整数");
        }
        try {
            return Math.addExact(System.currentTimeMillis(), Math.multiplyExact(seconds, 1000L));
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("duration_seconds 超出可表示范围");
        }
    }

    private static int modeRank(AgentSecurityConfig.ApprovalMode mode) {
        return switch (mode) {
            case MANUAL -> 0;
            case AUTO -> 1;
            case FULL_AUTO -> 2;
        };
    }

    private String actorId() {
        AgentExecutionContext context = approvalContext.get();
        return context == null || context.actorId() == null ? "local:default" : context.actorId();
    }

    private static String textArg(Map<String, Object> args, String key) {
        Object value = args.get(key);
        return value == null ? "" : value.toString().trim();
    }

    private record TargetResolution(CronJob job, String message) {
        static TargetResolution found(CronJob job) { return new TargetResolution(job, null); }
        static TargetResolution error(String message) { return new TargetResolution(null, message); }
    }

    /**
     * 立即运行任务（R-C7）。复用 submitJob 路径，不绕过状态机。
     *
     * @param args 参数映射，必须包含 job_id 字段
     * @return 运行结果信息
     */
    private String runJob(Map<String, Object> args) {
        String jobId = (String) args.get("job_id");
        if (jobId == null || jobId.isEmpty()) {
            return "Error: job_id is required for run";
        }
        String conflict = cronService.runNow(jobId);
        if (conflict != null) {
            return conflict;
        }
        return "已提交任务 " + jobId + "，结果将写入运行历史";
    }

    /**
     * 通过 Agent 执行任务。
     * 
     * @param job 定时任务
     * @param jobChannel 通道名称
     * @param jobChatId 聊天 ID
     * @return 执行结果
     */
    private String executeJobThroughAgent(CronJob job, String jobChannel, String jobChatId) {
        // R-C8：会话归属。fresh（默认）每次干净开始（cron-{id}-{runId}）；
        // persist 沿用同一会话累积上下文（cron-{id}）。
        String threadMode = job.getPayload() == null ? "fresh" : job.getPayload().effectiveThreadMode();
        String sessionKey = "persist".equals(threadMode)
                ? "cron-" + job.getId()
                : "cron-" + job.getId() + "-" + (job.getState().getRunId() == null
                        ? String.valueOf(System.currentTimeMillis()) : job.getState().getRunId());

        try {
            AgentSecurityConfig.ApprovalMode effectiveMode = cronService.effectivePermission(job).effectiveMode();
            executor.processDirectWithChannel(
                    job.getPayload().getMessage(),
                    sessionKey,
                    jobChannel,
                    jobChatId,
                    effectiveMode
            );
            // 响应会通过 MessageBus 由 AgentRuntime 自动发送
            return "ok";
        } catch (Exception e) {
            logger.error("Failed to execute cron job", Map.of(
                    "job_id", job.getId(),
                    "error", e.getMessage()
            ));
            return "Error: " + e.getMessage();
        }
    }
}
