package com.zl.ai.gladosclaw.providers;

/** Compatibility alias for code that wants to discover cancellation support. */
public interface CancellableLLMProvider extends LLMProvider, LLMProvider.Cancellable {
}
