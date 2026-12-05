package com.zl.ai.gladosclaw.harness.microkernel;

import lombok.Getter;
import lombok.Setter;

import java.util.ArrayList;
import java.util.List;

@Getter
@Setter
/**
 * 微内核工作单元。
 */
public class MicroTask {
    private String id;
    private String name;
    private String prompt;
    private String role;
    private boolean requireApproval;
    private List<String> dependsOn = new ArrayList<>();

    private String result;
    private volatile String status = "PENDING"; // PENDING/RUNNING/COMPLETED/FAILED/SKIPPED
    private long tokensUsed;
    private long tokensReserved;
    private long tokensReleased;

    public MicroTask() {}

    public MicroTask(String id, String name, String prompt) {
        this.id = id;
        this.name = name;
        this.prompt = prompt;
    }

    public boolean dependenciesDone(java.util.Map<String, MicroTask> byId) {
        for (String dep : dependsOn) {
            MicroTask d = byId.get(dep);
            if (d == null || !"COMPLETED".equals(d.status)) return false;
        }
        return true;
    }

}
