package com.zl.ai.gladosclaw.cli;

import com.zl.ai.gladosclaw.channels.PairingStore;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ConfigLoader;
import com.zl.ai.gladosclaw.security.SecurityAuditService;

import java.util.List;
import java.util.Map;

/**
 * Read-only security commands.
 *
 * <p>{@code audit} 是安全姿态检查（FR-CH-R04：与 REST /api/security/audit 共用同一
 * 规则源）；{@code status} 输出 v3 的四组授权配置，让 CLI 与设置页看到同一份语义
 * （§18 CLI 安全命令需与新模式一致）。</p>
 */
public class SecurityCommand extends CliCommand {
    @Override public String name() { return "security"; }
    @Override public String description() { return "检查安全配置"; }

    @Override
    public int execute(String[] args) throws Exception {
        if (args.length == 1 && "status".equalsIgnoreCase(args[0])) {
            return printStatus();
        }
        if (args.length != 1 || !"audit".equalsIgnoreCase(args[0])) {
            printHelp();
            System.out.println("用法: glados security audit");
            System.out.println("      glados security status");
            return 1;
        }
        Config config = ConfigLoader.load(getConfigPath());
        PairingStore pairings = new PairingStore(config.getWorkspacePath());
        // CLI 本地运行无渠道运行时健康数据，传空映射跳过运行时检查
        List<SecurityAuditService.Finding> findings =
                SecurityAuditService.audit(config, pairings, Map.of());
        System.out.println("Security audit");
        if (findings.isEmpty()) {
            System.out.println("[info] 未发现配置项问题");
            return 0;
        }
        for (SecurityAuditService.Finding finding : findings) {
            System.out.println("[" + finding.level() + "] [" + finding.id() + "] " + finding.message());
            if (!finding.remediation().isBlank()) {
                System.out.println("         修复提示: " + finding.remediation());
            }
        }
        return findings.stream().anyMatch(finding -> "critical".equals(finding.level())) ? 2 : 0;
    }

    /** 输出当前生效的四组安全设置（模式、目录范围、命令规则、审计 AI）。 */
    private int printStatus() throws Exception {
        Config config = ConfigLoader.load(getConfigPath());
        var security = config.getAgent().getSecurity();
        String modeLabel = switch (security.getApprovalMode()) {
            case MANUAL -> "手动";
            case AUTO -> "自动";
            case FULL_AUTO -> "全自动";
        };
        String scopeLabel = security.getFileAccess()
                == com.zl.ai.gladosclaw.config.AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE
                ? "允许工作空间外访问" : "仅工作空间（可申请单次外部访问）";
        long enabledRules = security.getCommandRules().stream().filter(rule -> rule.enabled()).count();
        System.out.println("Security policy v" + security.getApprovalPolicyVersion());
        System.out.println("  授权审批模式: " + modeLabel + "（" + security.getApprovalMode().name() + "）");
        System.out.println("  文件与工作空间访问: " + scopeLabel);
        System.out.println("  命令审批规则: " + enabledRules + " / " + security.getCommandRules().size() + " 条启用");
        security.getCommandRules().stream()
                .filter(rule -> rule.enabled())
                .forEach(rule -> System.out.println("    - " + rule.name() + " [" + rule.matchType()
                        + "] " + rule.pattern()));
        var audit = security.getAuditAi();
        System.out.println("  安全审计 AI: " + (audit.isEnabled()
                ? "已开启（模型 " + audit.getModel() + "）" : "未开启"));
        if (!audit.isEnabled()) {
            System.out.println("    提示：开启后可由审计模型代审需要审批的命令，并留下审计记录。");
        }
        return 0;
    }
}
