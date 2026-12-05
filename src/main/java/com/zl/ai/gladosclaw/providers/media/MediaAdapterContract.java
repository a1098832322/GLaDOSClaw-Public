package com.zl.ai.gladosclaw.providers.media;

import com.zl.ai.gladosclaw.config.ModelsConfig;

/** Compact, credential-free contract for tool model discovery. */
public final class MediaAdapterContract {
    private MediaAdapterContract() {}
    public static String describe(ModelsConfig.ModelDefinition model) {
        if (model == null || model.getMediaAdapter() == null) return "";
        var binding = model.getMediaAdapter(); var operation = binding.selected();
        var contract = MediaAdapterCatalog.JSON.createObjectNode();
        contract.put("adapter", binding.getId()); contract.put("version", binding.getSnapshot().getVersion());
        contract.set("parameters", MediaAdapterCatalog.JSON.valueToTree(operation.getParameters()));
        contract.set("inputs", MediaAdapterCatalog.JSON.valueToTree(operation.getInputs()));
        contract.set("exclusiveInputs", MediaAdapterCatalog.JSON.valueToTree(operation.getExclusiveInputs()));
        return "；适配参数契约（扩展参数放 options，勿重复提供顶层同名参数）：" + contract;
    }
}
