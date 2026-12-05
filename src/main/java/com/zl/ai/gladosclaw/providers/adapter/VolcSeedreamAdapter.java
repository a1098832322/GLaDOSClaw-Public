package com.zl.ai.gladosclaw.providers.adapter;

import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;

/**
 * 火山方舟 Seedream 协议适配器（需求 §4.2；Phase 0 矩阵第 2 行）。
 *
 * <p>与 OpenAI Images 同源但<b>不是</b>同一协议：端点仍是
 * {@code /images/generations}，JSON 体额外固定 {@code response_format=b64_json}、
 * {@code watermark=false}，且图生图<b>不走</b> {@code /images/edits}，而是把参考图
 * 以 data URL 数组放进 {@code image} 字段。这些差异正是本类存在的理由——
 * 不合并进 {@link OpenAiImagesAdapter}，否则又要按厂商名写 if。</p>
 */
public final class VolcSeedreamAdapter extends OpenAiImagesAdapter {

    @Override
    public ImageGenerationProtocol protocolId() {
        return ImageGenerationProtocol.VOLC_SEEDREAM;
    }

    @Override
    public AdapterCapabilities capabilities() {
        return AdapterCapabilities.syncJson();
    }

    @Override
    protected boolean isVolc() {
        return true;
    }
}
