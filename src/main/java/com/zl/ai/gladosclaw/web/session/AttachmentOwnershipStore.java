package com.zl.ai.gladosclaw.web.session;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.TeamConfig;
import com.zl.ai.gladosclaw.security.OperatorAuthorization;
import com.zl.ai.gladosclaw.security.OperatorScopes;
import com.zl.ai.gladosclaw.tools.GeneratedImageOwnership;
import com.zl.ai.gladosclaw.tools.GeneratedImageStore;
import com.zl.ai.gladosclaw.tools.GeneratedVideoStore;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 上传附件归属登记与读取授权（N-02）。
 *
 * <p>上传时由 {@code UploadHandler} 以上传者为 owner 登记 {@code uploads/<file>}；
 * 读取方（{@code FilesHandler} 渲染路径、{@code ChatHandler} 消息引用路径）用
 * {@link #canRead} 做归属校验——随机文件名只是不可枚举性，不是授权。</p>
 *
 * <p><strong>授权契约（2026-09-22 用户拍板）</strong>：</p>
 * <ul>
 *   <li>认证未启用（匿名/单用户部署）：全部放行——公开边界，不假装多用户隔离；</li>
 *   <li>归属记录缺失（登记功能上线前上传的历史文件）：放行已认证用户——
 *       拒绝只对新上传生效，不破坏既有会话的附件渲染；</li>
 *   <li>有归属记录：上传者本人、{@code operator.admin} scope（owner 角色）、
 *       或角色允许查看他人会话（{@code sessionsOthers != "none"}）可读——
 *       与现有会话共享语义对齐，共享会话中的附件不裂图；其余用户拒绝。</li>
 * </ul>
 *
 * <p>持久化在 {@code state/attachment-ownership.json}（运行时控制面目录，
 * 与子代理隔离快照的排除契约一致）。读取在内存未命中时会重读磁盘一次，
 * 因此任何实例都能读到其他实例刚登记的归属。</p>
 *
 * <p><strong>写入是读-改-写</strong>（2026-09-26）：生图链路成为第二个写入方后，
 * 各实例各自持有的内存视图不再完整——若直接整体覆写，后写的实例会把先写实例刚登记的
 * 记录抹掉。因此每次 {@link #record} 先重读磁盘再合并，保证跨实例不丢记录。</p>
 *
 * <p><strong>生成图目录强制归属</strong>：{@code uploads/generated-images/} 是本次
 * 改造新增的目录，不存在"登记功能上线前的历史文件"，因此认证开启时缺少归属记录
 * 一律拒绝；普通上传附件保留原有的历史文件兼容语义。</p>
 */
public final class AttachmentOwnershipStore implements GeneratedImageOwnership {
    /**
     * 按工作空间共享的实例表。
     *
     * <p>生图工具与 Web 文件处理器必须看到同一张归属表；虽然本类已用文件做最终一致
     * 与读-改-写，但让运行时只持有一个实例更不容易出错（也少一次无谓的重读）。</p>
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, AttachmentOwnershipStore> SHARED =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 取工作空间共享实例；同一工作空间内所有调用方拿到同一个对象。 */
    public static AttachmentOwnershipStore shared(String workspace) {
        String key = workspace == null ? "" : workspace;
        return SHARED.computeIfAbsent(key, AttachmentOwnershipStore::new);
    }

    private final Path file;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, Ownership> ownerships = new LinkedHashMap<>();

    public AttachmentOwnershipStore(String workspace) {
        this.file = workspace == null || workspace.isBlank()
                ? null : Path.of(workspace, "state", "attachment-ownership.json");
        load();
    }

    /** 登记上传者/生成图归属。UUID 存储名实际不会冲突；同名路径以最后一次写入为准。 */
    @Override
    public synchronized void record(String relativePath, String owner, String originalName) {
        if (relativePath == null || relativePath.isBlank()) return;
        String resolvedOwner = owner == null || owner.isBlank() ? "owner" : owner;
        // 读-改-写：先合并磁盘上的最新状态，避免不同实例之间互相覆盖（生图工具与
        // 上传处理器各自持有实例，整体覆写会丢掉对方的登记）。
        reload();
        ownerships.put(relativePath, new Ownership(relativePath, resolvedOwner,
                originalName, System.currentTimeMillis()));
        save();
    }

    public synchronized String ownerOf(String relativePath) {
        Ownership hit = relativePath == null ? null : ownerships.get(relativePath);
        if (hit != null) return hit.owner;
        // 未命中兜底重读一次：另一个实例（或上次进程）可能刚登记了新附件。
        reload();
        hit = ownerships.get(relativePath);
        return hit == null ? null : hit.owner;
    }

    /** 生成图目录下的相对路径（该目录强制归属，无记录即拒绝）。 */
    public static boolean isGeneratedImagePath(String relativePath) {
        return relativePath != null && relativePath.startsWith(GeneratedImageStore.RELATIVE_PREFIX);
    }

    /** 按 N-02 授权契约判定 username 能否读取该附件。 */
    public boolean canRead(Config config, String username, String relativePath) {
        if (config == null || !config.isAuthEnabled()) return true;
        String owner = ownerOf(relativePath);
        if (owner == null) {
            // 生成图目录没有"历史文件"这回事：缺记录说明登记环节出了问题，
            // 此时必须 fail closed，而不是套用上传目录的兼容放行。
            return !isGeneratedImagePath(relativePath)
                    && (relativePath == null || !relativePath.startsWith(GeneratedVideoStore.RELATIVE_PREFIX));
        }
        if (username != null && !username.isBlank() && username.equals(owner)) return true;
        if (OperatorAuthorization.hasScope(config, username, OperatorScopes.ADMIN)) return true;
        TeamConfig team = config.getTeam();
        if (team != null && team.isEnabled()) {
            TeamConfig.TeamRole role = team.roleFor(username);
            if (role != null && role.getSessionsOthers() != null
                    && !"none".equalsIgnoreCase(role.getSessionsOthers().trim())) {
                return true;
            }
        }
        return false;
    }

    private void load() {
        if (file == null) return;
        try {
            List<Ownership> loaded = AtomicJsonStore.readJsonOrNull(file, mapper,
                    new TypeReference<List<Ownership>>() {});
            if (loaded != null) {
                for (Ownership ownership : loaded) {
                    if (ownership == null || ownership.path == null || ownership.path.isBlank()
                            || ownership.owner == null || ownership.owner.isBlank()) continue;
                    ownerships.put(ownership.path, ownership);
                }
            }
        } catch (RuntimeException ignored) {
            // 登记数据损坏不能让附件链路不可用：按无记录处理（历史文件语义）。
        }
    }

    private synchronized void reload() {
        ownerships.clear();
        load();
    }

    private void save() {
        if (file == null) return;
        try {
            AtomicJsonStore.write(file, mapper.writeValueAsString(new ArrayList<>(ownerships.values())));
        } catch (Exception e) {
            throw new IllegalStateException("Unable to persist attachment ownership", e);
        }
    }

    public static class Ownership {
        public String path;
        public String owner;
        public String name;
        public long uploadedAt;

        public Ownership() {}

        Ownership(String path, String owner, String name, long uploadedAt) {
            this.path = path;
            this.owner = owner;
            this.name = name;
            this.uploadedAt = uploadedAt;
        }
    }
}
