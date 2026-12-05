package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.agent.MediaGenerationConfirmationService;

/** Receives the independent cost-confirmation broker for media generation tools. */
public interface MediaGenerationConfirmationAware {
    void setMediaGenerationConfirmationService(MediaGenerationConfirmationService service);
}
