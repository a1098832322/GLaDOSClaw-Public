package com.zl.ai.gladosclaw.multiagent;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.security.AuditLog;
import com.zl.ai.gladosclaw.security.OperatorAuthorization;
import com.zl.ai.gladosclaw.session.Session;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.session.SessionMetadata;
import lombok.RequiredArgsConstructor;
import lombok.Setter;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 专家身份解析器（需求 §4、§10.1、§17.1 ExpertIdentityResolverTest）。
 *
 * <p>负责把 {@code Session.metadata.expertId} 解析为当前有效的 {@link AgentDefinition}，
 * 并执行服务端权威校验：</p>
 * <ul>
 *   <li>专家不存在 → {@link Unavailability#NOT_FOUND}；</li>
 *   <li>专家被停用（offline）→ {@link Unavailability#DISABLED}；</li>
 *   <li>未配置身份 Prompt → {@link Unavailability#NO_PROMPT}；</li>
 *   <li>用户不在角色 agents 范围内 → {@link Unavailability#NO_ACCESS}。</li>
 * </ul>
 *
 * <p>权限判断始终读取当前有效专家定义和当前用户权限（§9.3），
 * {@code expertNameSnapshot} 只用于展示，绝不参与本判定。</p>
 */
@RequiredArgsConstructor
public class ExpertIdentityService {

    private static final com.zl.ai.gladosclaw.logger.GladosClawLogger logger =
            com.zl.ai.gladosclaw.logger.GladosClawLogger.getLogger("agent");

    /** 专家身份失效原因。 */
    public enum Unavailability {
        NOT_FOUND("专家不存在"),
        DISABLED("专家已停用"),
        NO_PROMPT("专家未配置身份 Prompt"),
        NO_ACCESS("无权使用该专家"),
        CONFIG_INVALID("专家模型配置无效");

        private final String label;

        Unavailability(String label) { this.label = label; }

        public String label() { return label; }
    }

    /** 解析成功后的专家身份视图（执行快照，§10.3）。 */
    public record ExpertView(String expertId, String name, String description, String systemPrompt,
                             String configVersion, String provider, String model,
                             List<String> allowedTools) {
        public boolean hasToolRestrictions() {
            return allowedTools != null && !allowedTools.isEmpty();
        }
    }

    /** 解析结果：{@code view == null} 且 {@code unavailability == null} 表示会话未绑定专家。 */
    public record Resolution(ExpertView view, Unavailability unavailability, String detail) {

        public static final Resolution NO_BINDING = new Resolution(null, null, null);

        public boolean available() { return view != null; }

        /** 会话绑定了专家但当前不可用：禁止以该身份发送新消息（§5.6）。 */
        public boolean unavailable() { return view == null && unavailability != null; }

        public String detail() { return detail != null ? detail : (unavailability != null ? unavailability.label : null); }

        public String expertModel() { return view != null ? view.model() : null; }

        /** 绑定了专家返回视图，普通助手返回 {@code null}（供身份作用域安装）。 */
        public ExpertView viewOrNull() { return view; }
    }

    /** 绑定专家失效异常：由聊天链路转为明确错误，不静默降级到普通助手。 */
    public static class ExpertUnavailableException extends RuntimeException {
        public ExpertUnavailableException(String message) { super(message); }
    }

    private final SessionManager sessionManager;
    private final Config config;
    @Setter
    private volatile AgentRegistry agentRegistry;

    // ------------------------------------------------------------------
    // 解析
    // ------------------------------------------------------------------

    /** 按专家 ID + 当前用户解析有效专家身份。 */
    public Resolution resolve(String expertId, String username) {
        AgentRegistry registry = agentRegistry;
        if (registry == null) {
            return new Resolution(null, Unavailability.NOT_FOUND, "专家注册表不可用");
        }
        AgentDefinition agent = registry.get(expertId);
        if (agent == null) {
            return new Resolution(null, Unavailability.NOT_FOUND, Unavailability.NOT_FOUND.label);
        }
        if ("offline".equals(agent.getStatus())) {
            return new Resolution(null, Unavailability.DISABLED, Unavailability.DISABLED.label);
        }
        if (agent.getSystemPrompt() == null || agent.getSystemPrompt().isBlank()) {
            return new Resolution(null, Unavailability.NO_PROMPT, Unavailability.NO_PROMPT.label);
        }
        if (!OperatorAuthorization.canUseAgent(config, username, expertId)) {
            return new Resolution(null, Unavailability.NO_ACCESS, Unavailability.NO_ACCESS.label);
        }
        return new Resolution(new ExpertView(agent.getId(), agent.getName(), agent.getDescription(),
                agent.getSystemPrompt(), String.valueOf(agent.getUpdatedAt()), agent.getProvider(),
                agent.getModel(),
                agent.getAllowedTools() == null ? List.of() : List.copyOf(agent.getAllowedTools())),
                null, null);
    }

    /**
     * 解析会话当前绑定的专家身份。
     *
     * <p>只有 Web 主对话会话可以承载专家身份：BOT/cron 等通道会话不绑定专家，
     * 即使元数据残留 {@code expertId} 也按普通助手执行（§7.2 修订）。</p>
     *
     * @return {@link Resolution#NO_BINDING} 表示未绑定专家（普通助手）
     */
    public Resolution resolveForSession(String sessionKey, String username) {
        if (sessionKey == null || sessionKey.isBlank() || !isWebSession(sessionKey)) {
            return Resolution.NO_BINDING;
        }
        Session session = sessionManager.getOrCreate(sessionKey);
        SessionMetadata metadata = session.getMetadata();
        if (metadata == null || !metadata.hasExpertIdentity()) {
            return Resolution.NO_BINDING;
        }
        return resolve(metadata.getExpertId(), username);
    }

    // ------------------------------------------------------------------
    // 绑定 / 解除（§12.2）
    // ------------------------------------------------------------------

    /** 绑定结果。 */
    public record BindResult(boolean success, String error, String expertId, String expertName,
                             String conversationGroup, String configVersion) {
        public boolean success() { return success; }
    }

    /**
     * 将会话绑定到专家身份。服务端校验专家状态与用户权限，
     * 不信任前端传来的 systemPrompt/allowedTools/model（§12.2）。
     *
     * <p>只有 Web 主对话会话可绑定：BOT/cron 等通道会话直接拒绝（§7.2 修订），
     * 避免通道会话被绑上专家身份后按专家 Prompt/模型/工具执行。</p>
     */
    public BindResult bindExpert(String sessionKey, String expertId, String username, String createdFrom) {
        if (expertId == null || expertId.isBlank()) {
            return new BindResult(false, "expertId 不能为空", null, null, null, null);
        }
        if (!isWebSession(sessionKey)) {
            AuditLog.denied("expert.identity.bind", username, String.valueOf(sessionKey),
                    "仅 Web 主对话会话可绑定专家身份");
            return new BindResult(false, "仅 Web 主对话会话可绑定专家身份", expertId, null, null, null);
        }
        Resolution resolution = resolve(expertId, username);
        if (resolution.unavailable()) {
            AuditLog.denied("expert.identity.bind", username, expertId, resolution.detail());
            return new BindResult(false, resolution.detail(), expertId, null, null, null);
        }
        ExpertView view = resolution.view();
        Session session = sessionManager.getOrCreate(sessionKey);
        SessionMetadata metadata = session.metadata();
        boolean switching = metadata.hasExpertIdentity() && !Objects.equals(metadata.getExpertId(), expertId);
        metadata.setExpertId(view.expertId());
        if (agentRegistry != null) {
            AgentDefinition agent = agentRegistry.get(expertId);
            if (agent != null && agent.getDefaultCapabilityPacks() != null && !agent.getDefaultCapabilityPacks().isEmpty()) {
                metadata.setCapabilityPacks(agent.getDefaultCapabilityPacks().stream().distinct().limit(3)
                    .map(id -> new SessionMetadata.CapabilityPackBinding(id, "", "", "user", null)).toList());
            }
        }
        metadata.setExpertNameSnapshot(view.name());
        metadata.setExpertConfigVersion(view.configVersion());
        metadata.setCreatedFrom(createdFrom != null && !createdFrom.isBlank()
                ? createdFrom : SessionMetadata.CREATED_FROM_ROLE_SELECTOR);
        metadata.setConversationGroup(SessionMetadata.GROUP_EXPERT_TEAM);
        if (metadata.getSource() == null) {
            metadata.setSource(sourceForKey(sessionKey));
        }
        sessionManager.save(session);
        AuditLog.event("expert.identity.bind", username, sessionKey,
                "expert=" + view.expertId() + ",version=" + view.configVersion()
                        + (switching ? ",switched=true" : ""));
        logger.info("Expert identity bound", Map.of("session", sessionKey, "expert", view.expertId()));
        return new BindResult(true, null, view.expertId(), view.name(),
                metadata.getConversationGroup(), view.configVersion());
    }

    // ------------------------------------------------------------------
    // 模型/Provider 契约（验收 §3 P1）
    // ------------------------------------------------------------------

    /**
     * 专家实际生效的模型与 Provider（供 UI 展示与审计）。
     *
     * @param source {@code expert} 表示由专家配置决定，{@code global-default} 表示沿用全局默认
     */
    public record EffectiveBinding(String model, String provider, String source) {}

    /**
     * 校验专家的模型/Provider 配置契约。
     *
     * <p>契约（本轮拍板）：<b>专家的 model 必须引用一个已登记模型，由模型定义唯一决定
     * Provider</b>；专家的 provider 字段只作为一致性声明，若与模型定义不一致即报错，
     * 不允许静默按模型定义路由——那会让"专家指定了 A 提供商"变成一句空话。</p>
     *
     * @return 校验通过返回 {@code null}，否则返回可操作的错误说明
     */
    public String modelBindingError(AgentDefinition agent) {
        if (agent == null) return "专家配置缺失";
        String model = agent.getModel();
        String provider = agent.getProvider();
        if (model == null || model.isBlank()) {
            if (provider != null && !provider.isBlank()) {
                return "专家只配置了提供商（" + provider + "）但没有模型；"
                        + "请选择一个已登记模型，由模型定义决定实际路由";
            }
            // 两者都为空：沿用全局默认，这是允许的
            return null;
        }
        com.zl.ai.gladosclaw.config.ModelsConfig.ModelDefinition definition = config.getModels().getDefinitions().get(model);
        if (definition == null) {
            return "专家模型未登记：" + model + "；请先在模型管理中登记该模型";
        }
        if (definition.getProvider() == null || definition.getProvider().isBlank()
                || definition.getModel() == null || definition.getModel().isBlank()) {
            return "专家模型定义不完整：" + model;
        }
        com.zl.ai.gladosclaw.config.ProvidersConfig.ProviderConfig providerConfig = config.getProviders().getByName(definition.getProvider());
        if (providerConfig == null || !providerConfig.isValid()) {
            return "专家模型的提供商未配置或未授权：" + definition.getProvider();
        }
        if (provider != null && !provider.isBlank() && !provider.equals(definition.getProvider())) {
            return "专家声明的提供商（" + provider + "）与模型定义（" + definition.getProvider()
                    + "）不一致；请改为一致，或清空提供商由模型定义决定路由";
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 会话标题快照（验收 §3 P1）
    // ------------------------------------------------------------------

    /** 标题快照长度上限：标题会进入会话列表与专家分组，必须有界。 */
    private static final int TITLE_SNAPSHOT_MAX = 40;

    /**
     * 把专家会话的首条用户消息固化为标题快照。
     *
     * <p>只在"绑定专家 + 尚无标题"时写入一次：用户改名后不再被首条消息覆盖，
     * 专家改名也不会改写历史标题（快照语义）。普通会话不写标题，行为不变。</p>
     *
     * @return 本次是否写入了标题
     */
    public boolean snapshotTitleIfAbsent(String sessionKey, String firstUserMessage) {
        if (sessionKey == null || !isWebSession(sessionKey)
                || firstUserMessage == null || firstUserMessage.isBlank()) {
            return false;
        }
        Session session = sessionManager.getOrCreate(sessionKey);
        SessionMetadata metadata = session.metadata();
        if (!metadata.hasExpertIdentity() || metadata.getTitle() != null) return false;
        String title = firstUserMessage.replaceAll("\\s+", " ").trim();
        if (title.length() > TITLE_SNAPSHOT_MAX) {
            title = title.substring(0, TITLE_SNAPSHOT_MAX) + "…";
        }
        metadata.setTitle(title);
        sessionManager.save(session);
        return true;
    }

    /**
     * 按专家 ID 校验模型契约；专家不存在或注册表不可用时返回 {@code null}（由 resolve 负责报错）。
     */
    public String modelBindingErrorFor(String expertId) {
        AgentRegistry registry = agentRegistry;
        if (registry == null || expertId == null || expertId.isBlank()) return null;
        return modelBindingError(registry.get(expertId));
    }

    /** 专家实际生效的模型与 Provider；未绑定专家时返回 {@code null}。 */
    public EffectiveBinding effectiveBinding(ExpertView view) {
        if (view == null) return null;
        if (view.model() == null || view.model().isBlank()) {
            return new EffectiveBinding(config.getAgent().getModel(), globalDefaultProvider(),
                    "global-default");
        }
        com.zl.ai.gladosclaw.config.ModelsConfig.ModelDefinition definition = config.getModels().getDefinitions().get(view.model());
        String provider = definition != null && definition.getProvider() != null
                && !definition.getProvider().isBlank()
                ? definition.getProvider()
                : (view.provider() == null ? "" : view.provider());
        return new EffectiveBinding(view.model(), provider, "expert");
    }

    /** 全局默认模型对应的 Provider；无法反查时回退到 AgentConfig.provider。 */
    private String globalDefaultProvider() {
        String defaultModel = config.getAgent().getModel();
        com.zl.ai.gladosclaw.config.ModelsConfig.ModelDefinition definition = defaultModel == null
                ? null : config.getModels().getDefinitions().get(defaultModel);
        if (definition != null && definition.getProvider() != null && !definition.getProvider().isBlank()) {
            return definition.getProvider();
        }
        String fallback = config.getAgent().getProvider();
        return fallback == null ? "" : fallback;
    }

    /** 解除专家身份绑定（§13.3）：会话回到普通分组，不复制会话。 */
    public BindResult unbindExpert(String sessionKey, String username) {
        Session session = sessionManager.getOrCreate(sessionKey);
        // 注意用可变内部视图 metadata()：getMetadata() 返回副本，改副本不影响会话状态
        SessionMetadata metadata = session.metadata();
        if (metadata == null || !metadata.hasExpertIdentity()) {
            return new BindResult(true, null, null, null, SessionMetadata.GROUP_NORMAL, null);
        }
        String previous = metadata.getExpertId();
        metadata.setExpertId(null);
        metadata.setExpertNameSnapshot(null);
        metadata.setExpertConfigVersion(null);
        metadata.setCreatedFrom(null);
        metadata.setConversationGroup(SessionMetadata.GROUP_NORMAL);
        sessionManager.save(session);
        AuditLog.event("expert.identity.unbind", username, sessionKey, "expert=" + previous);
        return new BindResult(true, null, null, null, SessionMetadata.GROUP_NORMAL, null);
    }

    /** 当前绑定（GET expert-identity）：返回快照信息，有效性由调用方按需再解析。 */
    public SessionMetadata currentBinding(String sessionKey) {
        Session session = sessionManager.getOrCreate(sessionKey);
        return session.getMetadata();
    }

    /**
     * 该会话是否可承载专家身份：只有 Web 主对话会话可以（§7.2 修订）。
     * BOT/cron 等通道会话的查询与绑定都应视为"未绑定专家"。
     */
    public boolean supportsExpertIdentity(String sessionKey) {
        return isWebSession(sessionKey);
    }

    // ------------------------------------------------------------------
    // 会话来源辅助
    // ------------------------------------------------------------------

    /** 只有 Web 主对话会话可承载专家身份（§7.2 修订）：BOT/cron 等通道会话一律不绑定。 */
    private boolean isWebSession(String sessionKey) {
        return sessionKey != null && sessionKey.startsWith("web:");
    }

    private String sourceForKey(String sessionKey) {
        return sessionKey.startsWith("web:") ? SessionMetadata.SOURCE_WEB : SessionMetadata.SOURCE_CHANNEL;
    }
}
