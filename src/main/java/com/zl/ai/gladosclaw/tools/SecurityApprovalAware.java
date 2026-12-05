package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.agent.AgentExecutionContext;

/** Receives the conversation-scoped approval broker and session key. */
public interface SecurityApprovalAware {
    void setApprovalService(SecurityApprovalService service);
    void setApprovalSessionKey(String sessionKey);

    /** Optional per-call execution identity used for turn-scoped delegated grants. */
    default void setApprovalExecutionContext(AgentExecutionContext context) {
    }

    default void clearApprovalContext() {
    }
}
