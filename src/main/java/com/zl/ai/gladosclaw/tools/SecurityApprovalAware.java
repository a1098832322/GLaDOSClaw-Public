package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.security.SecurityApprovalService;

/** Receives the conversation-scoped approval broker and session key. */
public interface SecurityApprovalAware {
    void setApprovalService(SecurityApprovalService service);
    void setApprovalSessionKey(String sessionKey);

    default void clearApprovalContext() {
    }
}
