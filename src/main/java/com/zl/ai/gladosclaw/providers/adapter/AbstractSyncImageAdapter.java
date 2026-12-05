package com.zl.ai.gladosclaw.providers.adapter;

import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import com.zl.ai.gladosclaw.providers.ImageGenerationResult;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import okhttp3.Response;

import java.io.IOException;

/**
 * 同步协议适配器骨架（需求 §4.2）：提交即结果，不需要轮询。
 *
 * <p>把「发送 → 非 2xx 走 {@link ImageProtocolAdapter#mapError} → 解析」这段
 * 七个同步协议完全一致的流程收敛在这里；子类只实现 {@link #parse}。</p>
 */
public abstract class AbstractSyncImageAdapter implements ImageProtocolAdapter {

    @Override
    public AdapterCapabilities capabilities() {
        return AdapterCapabilities.syncJson();
    }

    @Override
    public ProviderSubmission submit(PreparedImageRequest prepared,
                                     ImageGenerationRequest request,
                                     ModelsConfig.ModelDefinition definition,
                                     ProvidersConfig.ProviderConfig provider,
                                     CancellationToken token) throws IOException {
        String text;
        try (Response response = AdapterSupport.execute(prepared)) {
            try {
                text = AdapterSupport.readBody(response, this);
            } catch (IOException e) {
                // 失败现场（endpoint/model/status/脱敏摘录）必须留痕，再原样上抛给候选模型切换逻辑
                AdapterSupport.logHttpFailure(prepared.url(), request, definition, response.code(), e.getMessage());
                throw e;
            }
        }
        return ProviderSubmission.completed(parse(text, definition, provider));
    }

    /** 解析 2xx 响应体；不得在此发起额外的模型回退或参数修正。 */
    protected abstract ImageGenerationResult parse(String text,
                                                   ModelsConfig.ModelDefinition definition,
                                                   ProvidersConfig.ProviderConfig provider) throws IOException;
}
