package com.zl.ai.gladosclaw.providers;

import lombok.Getter;
import lombok.Setter;

import java.util.Objects;

@Getter
@Setter
/**
 * Trusted model provenance captured at execution time and persisted with a message.
 * It is intentionally independent from the current global model setting.
 */
public class ModelInfo {
    private String providerId;
    private String providerDisplayName;
    private String requestedModel;
    private String effectiveModelId;
    private String modelDisplayName;
    private String modelSource;
    private String routingReason;
    private String identityConfidence;
    private String underlyingDisclosure;
    private String generationAttemptId;

    public ModelInfo() {
    }

    public ModelInfo(String providerId, String effectiveModelId, String modelSource) {
        this.providerId = providerId;
        this.providerDisplayName = providerId;
        this.effectiveModelId = effectiveModelId;
        this.modelDisplayName = effectiveModelId;
        this.modelSource = modelSource;
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof ModelInfo info)) return false;
        return Objects.equals(providerId, info.providerId)
                && Objects.equals(providerDisplayName, info.providerDisplayName)
                && Objects.equals(requestedModel, info.requestedModel)
                && Objects.equals(effectiveModelId, info.effectiveModelId)
                && Objects.equals(modelDisplayName, info.modelDisplayName)
                && Objects.equals(modelSource, info.modelSource)
                && Objects.equals(routingReason, info.routingReason)
                && Objects.equals(identityConfidence, info.identityConfidence)
                && Objects.equals(underlyingDisclosure, info.underlyingDisclosure)
                && Objects.equals(generationAttemptId, info.generationAttemptId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(providerId, providerDisplayName, requestedModel, effectiveModelId,
                modelDisplayName, modelSource, routingReason, identityConfidence,
                underlyingDisclosure, generationAttemptId);
    }
}
