package com.zl.ai.gladosclaw.execution;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Builds and validates the final argv before any approval decision is made. */
public final class ExecutionPlanFactory {
    private ExecutionPlanFactory() { }

    public static ExecutionPlan create(String command, String workingDirectory, String workspaceRoot,
                                       ExecBackend requestedBackend, ExecBackend configuredBackend,
                                       String configuredDistro, WslWorkingDirectoryMode mappingMode,
                                       ExecutionEnvironmentSnapshot environment) throws ExecutionPlanException {
        if (command == null || command.isBlank()) throw new ExecutionPlanException("INCOMPLETE_PARSE", "命令不能为空");
        ExecutionRoute route = ExecutionRouter.route(command, requestedBackend, configuredBackend,
                configuredDistro, environment);
        if (!route.successful()) throw new ExecutionPlanException(route.errorCode(), route.reason());

        String cwd = workingDirectory == null || workingDirectory.isBlank()
                ? (workspaceRoot == null || workspaceRoot.isBlank() ? System.getProperty("user.dir") : workspaceRoot)
                : workingDirectory;
        String effectiveWorkspaceRoot = workspaceRoot == null || workspaceRoot.isBlank() ? cwd : workspaceRoot;
        String mapped = cwd;
        String pathMapping = "native";
        if (environment.windows() && route.selectedBackend() == ExecBackend.WSL) {
            WslPathMapper.Mapping mapping = WslPathMapper.map(cwd, effectiveWorkspaceRoot, route.distro());
            mapped = mapping.mapped();
            pathMapping = mapping.original() + " -> " + mapping.mapped();
        }

        List<String> argv = buildArgv(command, route, environment);
        String concreteMappedCwd = mapped;
        List<String> finalArgv = argv.stream().map(value -> "<mapped-cwd>".equals(value) ? concreteMappedCwd : value).toList();
        return new ExecutionPlan(UUID.randomUUID().toString(), route.requestedBackend(), route.selectedBackend(),
                route.distro(), finalArgv, finalArgv, cwd, mapped, effectiveWorkspaceRoot,
                route.selectedBackend() == ExecBackend.CMD ? "windows-1252" : StandardCharsets.UTF_8.name(),
                pathMapping, Instant.now(), route.reason());
    }

    private static List<String> buildArgv(String command, ExecutionRoute route,
                                           ExecutionEnvironmentSnapshot environment) throws ExecutionPlanException {
        List<String> argv = new ArrayList<>();
        switch (route.selectedBackend()) {
            case WSL -> {
                if (route.distro().isBlank()) throw new ExecutionPlanException("NO_DEFAULT_DISTRO", "没有可用的默认 WSL 发行版");
                if (environment.wsl().executable().isBlank()) throw new ExecutionPlanException("WSL_UNAVAILABLE", "WSL 可执行文件不可用");
                argv.add(environment.wsl().executable());
                argv.add("-d"); argv.add(route.distro());
                argv.add("--cd"); argv.add("<mapped-cwd>");
                argv.add("--"); argv.add("bash"); argv.add("-lc"); argv.add(command);
            }
            case POWERSHELL -> {
                String executable = environment.preferredPowerShell().executable();
                if (executable.isBlank()) throw new ExecutionPlanException("POWERSHELL_UNAVAILABLE", "PowerShell 不可用");
                argv.add(executable); argv.add("-NoLogo"); argv.add("-NoProfile");
                argv.add("-NonInteractive"); argv.add("-Command"); argv.add(command);
            }
            case CMD -> {
                String executable = environment.cmd().executable();
                if (executable.isBlank()) throw new ExecutionPlanException("CMD_UNAVAILABLE", "CMD 不可用");
                argv.add(executable); argv.add("/d"); argv.add("/s"); argv.add("/c"); argv.add(command);
            }
            case AUTO -> throw new ExecutionPlanException("BACKEND_START_FAILED", "未选择执行后端");
        }
        return List.copyOf(argv);
    }

    public static List<String> materializeArgv(ExecutionPlan plan) {
        return plan.execArgv().stream().map(value -> "<mapped-cwd>".equals(value) ? plan.mappedCwd() : value).toList();
    }
}
