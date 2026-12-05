package com.zl.ai.gladosclaw.tools;

/** Tool contract for using the isolated workspace of the current attempt. */
public interface WorkspaceAware {
    void setExecutionWorkspace(String workspace);
    void clearExecutionWorkspace();
}
