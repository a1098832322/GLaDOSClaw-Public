package com.zl.ai.gladosclaw.providers;

import java.util.Optional;

/**
 * Provider 原生流式恢复能力接口（需求 §4.2 P2.1/§14.3）。
 *
 * <p>有些 Provider 支持真正的断点续传（游标、{@code Last-Event-ID}），
 * 能接着读同一条流。Responses 的 {@code previous_response_id} 是上下文串联，
 * 不是读取同一条流的游标，也不能用来承诺不重复计费。
 * 这类能力必须由 Provider 显式声明，<b>不允许猜测</b>：默认实现一律返回"不支持"，
 * 上层据此走"部分中断 + 手动继续"而不是假装能续传。</p>
 *
 * <p>本期只落地接口与默认实现：当前 HTTP Provider 的 Chat Completions 与无状态 Responses
 * 都不支持原生续传，因此 {@link #supportsNativeResume()} 恒为 false。将来接入支持
 * 游标的 Provider 时，实现本接口即可被上层自动识别。</p>
 */
public interface StreamResumeCapability {

    /** 该 Provider 是否支持原生流式续传。 */
    boolean supportsNativeResume();

    /**
     * 当前逻辑请求的续传游标；不支持或尚未开始时为空。
     *
     * <p>只允许返回 Provider 自己给出的不透明标识（如 response id），
     * 不得包含提示词、用户内容或凭据。</p>
     */
    default Optional<String> resumeCursor() {
        return Optional.empty();
    }

    /** 能力名称，用于日志与诊断（不含敏感信息）。 */
    default String capabilityName() {
        return "none";
    }

    /**
     * 从指定游标继续读取同一条流。
     *
     * <p>默认不支持：抛 {@link UnsupportedOperationException}，调用方必须先用
     * {@link #supportsNativeResume()} 判断。</p>
     */
    default LLMResponse resumeStream(String cursor, LLMProvider.StreamCallback callback) {
        throw new UnsupportedOperationException("当前 Provider 不支持原生流式续传");
    }

    /** 取某个 Provider 的续传能力；未实现该接口时返回"不支持"的默认实现。 */
    static StreamResumeCapability of(LLMProvider provider) {
        if (provider instanceof StreamResumeCapability capability) {
            return capability;
        }
        return new StreamResumeCapability() {
            @Override
            public boolean supportsNativeResume() {
                return false;
            }
        };
    }
}
