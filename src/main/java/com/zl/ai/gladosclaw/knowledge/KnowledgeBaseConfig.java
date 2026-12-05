package com.zl.ai.gladosclaw.knowledge;

/**
 * 本地知识库与向量库对接的根配置段（挂载于 {@code Config.knowledgeBase}）。
 *
 * <p>是否可用不由 {@link #enabled} 单独决定，而是看 {@link #store}/{@link #embedding}
 * 是否已配置——未配置时功能自然不可用（零配置可启动），{@code enabled} 仅用于
 * 用户已配置完整但想临时关闭的场景。</p>
 */
public class KnowledgeBaseConfig {

    private boolean enabled = true;
    private VectorStoreConfig store = new VectorStoreConfig();
    private EmbeddingConfig embedding = new EmbeddingConfig();
    private ChunkingConfig chunking = new ChunkingConfig();
    private RetrievalConfig retrieval = new RetrievalConfig();
    private SyncCheckConfig syncCheck = new SyncCheckConfig();

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    public VectorStoreConfig getStore() {
        if (store == null) store = new VectorStoreConfig();
        return store;
    }
    public void setStore(VectorStoreConfig store) { this.store = store == null ? new VectorStoreConfig() : store; }

    public EmbeddingConfig getEmbedding() {
        if (embedding == null) embedding = new EmbeddingConfig();
        return embedding;
    }
    public void setEmbedding(EmbeddingConfig embedding) { this.embedding = embedding == null ? new EmbeddingConfig() : embedding; }

    public ChunkingConfig getChunking() {
        if (chunking == null) chunking = new ChunkingConfig();
        return chunking;
    }
    public void setChunking(ChunkingConfig chunking) { this.chunking = chunking == null ? new ChunkingConfig() : chunking; }

    public RetrievalConfig getRetrieval() {
        if (retrieval == null) retrieval = new RetrievalConfig();
        return retrieval;
    }
    public void setRetrieval(RetrievalConfig retrieval) { this.retrieval = retrieval == null ? new RetrievalConfig() : retrieval; }

    public SyncCheckConfig getSyncCheck() {
        if (syncCheck == null) syncCheck = new SyncCheckConfig();
        return syncCheck;
    }
    public void setSyncCheck(SyncCheckConfig syncCheck) { this.syncCheck = syncCheck == null ? new SyncCheckConfig() : syncCheck; }

    /** 是否主动配置了可用的语义索引能力。 */
    public boolean semanticWanted() {
        return enabled && getEmbedding().isConfigured() && getStore().isConfigured()
                && !VectorStoreConfig.TYPE_NONE.equalsIgnoreCase(getStore().getType());
    }

    /**
     * Legacy strict predicate retained for callers that specifically mean the vector track.
     * New local-track code must use {@link #isEnabled()} or {@link #semanticWanted()}.
     */
    @Deprecated
    public boolean isUsable() {
        return semanticWanted();
    }
}
