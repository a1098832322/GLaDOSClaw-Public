package com.zl.ai.gladosclaw.agent.context;

import com.zl.ai.gladosclaw.config.RuntimeEnvironmentDetector;
import com.zl.ai.gladosclaw.config.ShellEnvironmentDetector;
import com.zl.ai.gladosclaw.execution.ExecutionEnvironmentSnapshot;
import com.zl.ai.gladosclaw.tools.ExecTool;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

/** Runtime paths used by the registered exec tool, without process environment values. */
public final class ExecutionEnvironmentSection implements ContextSection {
    private final Supplier<List<ShellEnvironmentDetector.Backend>> backends;

    public ExecutionEnvironmentSection() { this(ShellEnvironmentDetector::backends); }

    ExecutionEnvironmentSection(Supplier<List<ShellEnvironmentDetector.Backend>> backends) {
        this.backends = backends;
    }

    @Override public String name() { return "ExecutionEnvironment"; }

    @Override public String build(SectionContext context) {
        if (context.getTools() == null) return "";
        var tool = context.getTools().get("exec").orElse(null);
        if (!(tool instanceof ExecTool exec)) return "";
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
        if (windows) return windowsContext(exec);
        return "## 命令执行环境\n- 当前 shell: sh -c"
                + "\n- Python: " + runtime(exec.getPythonExecutablePath(), "python", "python3", "python")
                + "\n- Node.js: " + runtime(exec.getNodeExecutablePath(), "node", "node")
                + "\n- Shell 探测（仅供参考）: " + detectedBackends()
                + "\n- 运行时路径为配置值或启动环境中的探测结果；检测到其他 shell 不代表当前使用或支持切换。"
                + "\n- Shell 命令仍可能因别名、PATH 或命令名称而使用其他运行时；不要假定路径与实际调用必然一致。";
    }

    private String windowsContext(ExecTool exec) {
        try {
            ExecutionEnvironmentSnapshot env = exec.executionEnvironment(false, false);
            StringBuilder sb = new StringBuilder("## 命令执行环境\n")
                    .append("- 平台：").append(env.osName()).append(" ").append(env.architecture()).append('\n')
                    .append("- 默认策略：").append(exec.getExecBackend().wireValue()).append('\n')
                    .append("- PowerShell：").append(env.powershellAvailable() ? env.preferredPowerShell().version() : "不可用").append('\n')
                    .append("- CMD：").append(env.cmd().available() ? env.cmd().executable() : "不可用").append('\n')
                    .append("- WSL：").append(env.wsl().available() ? "可用" : "不可用（" + env.wsl().missingReason() + "）").append('\n')
                    .append("- WSL 默认发行版：").append(env.wsl().defaultDistro().isBlank() ? "无" : env.wsl().defaultDistro()).append('\n')
                    .append("- 可用后端：").append(availableBackends(env)).append('\n')
                    .append("- 可用发行版：").append(env.distros().stream().map(d -> d.name() + "(WSL " + d.version()
                            + ", bash=" + d.supports("bash") + ", grep=" + d.supports("grep")
                            + ", python=" + d.supports("python") + ", node=" + d.supports("node") + ")")
                            .collect(java.util.stream.Collectors.joining(", "))).append('\n')
                    .append("- 当前工作空间：").append(env.windowsWorkspace()).append('\n')
                    .append("- WSL 工作空间：").append(env.wslWorkspace().isBlank() ? "不可映射" : env.wslWorkspace()).append('\n')
                    .append("- 路径映射限制：普通 UNC、非当前发行版 WSL UNC 和解析失败路径会被拒绝。\n")
                    .append("- 输出编码策略：").append(env.outputCharset()).append('\n')
                    .append("- Linux 命令在 WSL 不可用时不能静默改写成 CMD。\n")
                    .append("- WSL、PowerShell、CMD 不代表系统级沙箱；仍遵守现有安全审批和工作空间边界。\n")
                    .append("- Python/Node/grep 能力只在探测到的 WSL 发行版中成立，不假设已安装任意软件包。");
            return sb.toString();
        } catch (RuntimeException e) {
            return "## 命令执行环境\n- Windows 后端探测不可用\n- 仍遵守现有安全审批和工作空间边界。";
        }
    }

    private static String availableBackends(ExecutionEnvironmentSnapshot env) {
        java.util.List<String> values = new java.util.ArrayList<>();
        if (env.wsl().available()) values.add("wsl");
        if (env.powershellAvailable()) values.add("powershell");
        if (env.cmd().available()) values.add("cmd");
        return values.isEmpty() ? "无" : String.join(", ", values);
    }

    private String detectedBackends() {
        try {
            List<ShellEnvironmentDetector.Backend> detected = backends.get();
            if (detected == null) return "探测不可用";
            String result = detected.stream().filter(b -> b != null && List.of(
                            "native-sh", "windows-powershell", "git-bash", "wsl").contains(b.id()))
                    .map(b -> b.id() + (b.available() ? " 可用" : " 不可用"))
                    .collect(java.util.stream.Collectors.joining("、"));
            return result.isEmpty() ? "探测不可用" : result;
        } catch (RuntimeException e) {
            return "探测不可用";
        }
    }

    private static String runtime(String configured, String runtime, String... names) {
        String path = configured == null || configured.isBlank()
                ? RuntimeEnvironmentDetector.detectRuntime(runtime).orElse(null)
                : RuntimeEnvironmentDetector.resolveConfiguredExecutable(configured, names);
        return path == null ? "不可用" : path.replace('\n', ' ').replace('\r', ' ');
    }
}
