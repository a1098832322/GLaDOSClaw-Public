package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.security.SecurityApprovalService;

/** Injects the current conversation context into tools that may need approval. */
public interface SecurityContextAware {
    void setSecurityApprovalService(SecurityApprovalService service);
    void setSecuritySessionKey(String sessionKey);
}
