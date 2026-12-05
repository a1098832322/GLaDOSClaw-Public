package com.zl.ai.gladosclaw.execution;

import java.time.Instant;
import java.util.List;

/** One immutable backend decision shared by approval, audit and process startup. */
public record ExecutionPlan(
        String planId,
        String requestedBackend,
        ExecBackend selectedBackend,
        String wslDistribution,
        List<String> policyArgv,
        List<String> execArgv,
        String originalCwd,
        String mappedCwd,
        String workspaceRoot,
        String outputCharset,
        String pathMapping,
        Instant createdAt,
        String reason) {
    public ExecutionPlan {
        planId = planId == null || planId.isBlank() ? java.util.UUID.randomUUID().toString() : planId;
        requestedBackend = requestedBackend == null ? "auto" : requestedBackend;
        selectedBackend = selectedBackend == null ? ExecBackend.AUTO : selectedBackend;
        wslDistribution = wslDistribution == null ? "" : wslDistribution;
        policyArgv = policyArgv == null ? List.of() : List.copyOf(policyArgv);
        execArgv = execArgv == null ? List.of() : List.copyOf(execArgv);
        originalCwd = originalCwd == null ? "" : originalCwd;
        mappedCwd = mappedCwd == null ? "" : mappedCwd;
        workspaceRoot = workspaceRoot == null ? "" : workspaceRoot;
        outputCharset = outputCharset == null || outputCharset.isBlank() ? "UTF-8" : outputCharset;
        pathMapping = pathMapping == null ? "" : pathMapping;
        createdAt = createdAt == null ? Instant.now() : createdAt;
        reason = reason == null ? "" : reason;
    }
}
