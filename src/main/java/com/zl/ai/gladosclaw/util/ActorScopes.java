package com.zl.ai.gladosclaw.util;

/**
 * 用户名到文件系统安全标识的转换（需求 §13.6 用户隔离）。
 *
 * <p>对话日记按用户分目录存储，用户名不能直接当目录名：{@code ../} 会穿出工作空间，
 * 不可见字符会让"同一个用户"在两个平台上落到不同目录。这里统一做白名单化：
 * 只保留 {@code [A-Za-z0-9._-]} 并折叠为小写。</p>
 *
 * <p><b>标识是大小写折叠的</b>：{@code Alice} 与 {@code alice} 会得到同一个标识。这在
 * 大小写不敏感的文件系统（macOS 默认、Windows）上是无法回避的，而团队配置里的用户名
 * 本身是大小写敏感的（{@code getUser} 用大小写敏感的 Map）。两者叠加就意味着
 * "两个不同认证身份共用一份私有数据"。因此隔离的正确性不能只靠本方法，必须由
 * 配置层面拒绝这类组合：{@link #findEquivalents} 供 {@code TeamConfig} 在启动与建用户时
 * 检出碰撞，{@code Config.validate()} 与建用户接口据此 fail closed（验收 §1 P0）。</p>
 *
 * <h3>与历史数据的关系</h3>
 * <p>早期实现同样折叠小写，因此既有落盘目录与 DREAMS.md 分区标记与本方法一致，
 * 不需要迁移；{@link #legacyCandidates} 仍保留为读取回退链，用于拓展未来标识方案时的
 * 兼容读取（当前只有一项）。</p>
 */
public final class ActorScopes {

    /** 无法解析出可用标识时使用的兜底标识（仅用于未启用认证的单用户部署）。 */
    public static final String DEFAULT_SCOPE = "owner";

    /** 归一化后的最大长度，避免超长用户名撑爆路径。 */
    private static final int MAX_LENGTH = 64;

    private ActorScopes() {
    }

    /**
     * 标识：用户名经白名单化并折叠小写后的结果；返回 null 表示不可用于隔离存储。
     *
     * <p>全为空、含路径分隔符或只剩点号时返回 null 而不是兜底值：调用方必须显式决定
     * 是拒绝请求（fail closed）还是回退到单用户路径，不能由本方法替它猜。含路径
     * 分隔符的用户名在任何真实团队配置里都不该存在，直接判为不可用比"替换成下划线"
     * 更不容易留下歧义。</p>
     */
    public static String normalize(String actor) {
        if (actor == null) return null;
        String trimmed = actor.trim();
        if (trimmed.isEmpty()) return null;
        if (trimmed.indexOf('/') >= 0 || trimmed.indexOf('\\') >= 0) return null;
        return sanitize(trimmed);
    }

    /**
     * 用于检测"两个用户名会落到同一标识"的比较键；与 {@link #normalize} 相同。
     *
     * <p>单独留一个名字是为了让调用点读起来是"碰撞检测"而不是"算目录名"：
     * {@code Alice} 与 {@code alice} 的键相同，正是因为它们的标识相同。</p>
     */
    public static String comparisonKey(String actor) {
        return normalize(actor);
    }

    private static String sanitize(String value) {
        StringBuilder builder = new StringBuilder(Math.min(value.length(), MAX_LENGTH));
        for (int index = 0; index < value.length() && builder.length() < MAX_LENGTH; index++) {
            char current = value.charAt(index);
            boolean allowed = (current >= 'a' && current <= 'z')
                    || (current >= 'A' && current <= 'Z')
                    || (current >= '0' && current <= '9')
                    || current == '.' || current == '_' || current == '-';
            builder.append(allowed ? Character.toLowerCase(current) : '_');
        }
        String sanitized = builder.toString();
        // 纯点号（"." / ".."）是路径穿越写法，白名单化后仍然危险，直接判为不可用
        if (sanitized.isEmpty() || sanitized.chars().allMatch(value2 -> value2 == '.')) return null;
        return sanitized;
    }

    /**
     * 多个用户名是否会在存储层面碰撞（大小写折叠后相同）。
     *
     * @return 第一组碰撞的用户名；没有碰撞时返回空
     */
    public static java.util.Optional<java.util.List<String>> findEquivalents(
            java.util.Collection<String> usernames) {
        if (usernames == null || usernames.isEmpty()) return java.util.Optional.empty();
        java.util.Map<String, String> seen = new java.util.LinkedHashMap<>();
        for (String username : usernames) {
            if (username == null || username.isBlank()) continue;
            String key = comparisonKey(username);
            if (key == null) continue;
            String previous = seen.putIfAbsent(key, username);
            if (previous != null && !previous.equals(username)) {
                java.util.List<String> collision = new java.util.ArrayList<>();
                collision.add(previous);
                collision.add(username);
                return java.util.Optional.of(collision);
            }
        }
        return java.util.Optional.empty();
    }

    /**
     * 该用户名可能对应的历史标识（顺序=读取回退链，先新后旧）。
     *
     * <p>当前标识方案与早期落盘数据一致，因此链上只有一项；保留这条读取回退链是为了
     * 让未来更换标识方案时，既有目录仍能被读到，而不是让用户的日记"看似丢失"。</p>
     */
    public static java.util.List<String> legacyCandidates(String actor) {
        String current = normalize(actor);
        java.util.List<String> candidates = new java.util.ArrayList<>();
        if (current != null) candidates.add(current);
        return candidates;
    }

    /**
     * 隔离启用但 actor 不可解析时使用的隔离目录名。
     *
     * <p>此时该请求已经不可能读到任何会话（策略一律拒绝），但存储作用域仍必须落在
     * 用户目录之下，绝不能退化成共享路径——否则一次畸形身份就会把数据写进所有人
     * 都能看到的地方。</p>
     */
    public static final String UNRESOLVED_SCOPE = "unresolved";

    /**
     * 把文件名解析为按 actor 隔离的路径（写入用：只用当前标识）。
     *
     * <p>隔离启用（{@code actor} 可解析）时落到 {@code <base>/users/<scope>/<fileName>}；
     * 否则沿用 {@code <base>/<fileName>} 的共享路径。文件名与目录名都经过白名单化，
     * 因此 {@code actor} 里的 {@code ../} 无法穿出 base 目录。</p>
     */
    public static java.nio.file.Path scopedPath(java.nio.file.Path base, String fileName, String actor) {
        String scope = normalize(actor);
        java.nio.file.Path safeFile = java.nio.file.Path.of(safeFileName(fileName));
        return scope == null ? base.resolve(safeFile)
                : base.resolve("users").resolve(scope).resolve(safeFile);
    }

    /**
     * 读取该 actor 的文件时依次尝试的候选路径（先当前标识，再历史标识）。
     *
     * <p>未来若更换标识方案，读路径要能命中旧标识，否则升级后用户的日记会"看似丢失"。
     * 写入永远只用 {@link #scopedPath}，所以候选链只在读侧存在。</p>
     */
    public static java.util.List<java.nio.file.Path> scopedReadPaths(
            java.nio.file.Path base, String fileName, String actor) {
        java.nio.file.Path safeFile = java.nio.file.Path.of(safeFileName(fileName));
        if (actor == null) return java.util.List.of(base.resolve(safeFile));
        java.util.List<String> scopes = legacyCandidates(actor);
        if (scopes.isEmpty()) {
            return java.util.List.of(base.resolve("users").resolve(UNRESOLVED_SCOPE).resolve(safeFile));
        }
        java.util.List<java.nio.file.Path> paths = new java.util.ArrayList<>(scopes.size());
        for (String scope : scopes) {
            java.nio.file.Path candidate = base.resolve("users").resolve(scope).resolve(safeFile);
            if (!paths.contains(candidate)) paths.add(candidate);
        }
        return paths;
    }

    /** 文件名白名单化：保留基本名字符，剔除分隔符与穿越写法。 */
    public static String safeFileName(String fileName) {
        if (fileName == null || fileName.isBlank()) return "unnamed";
        String trimmed = java.nio.file.Path.of(fileName).getFileName().toString();
        String cleaned = trimmed.replaceAll("[^A-Za-z0-9._-]", "_");
        if (cleaned.isEmpty() || cleaned.chars().allMatch(value -> value == '.')) return "unnamed";
        return cleaned;
    }
}
