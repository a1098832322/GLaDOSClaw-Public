package com.zl.ai.gladosclaw.channels;

import com.zl.ai.gladosclaw.security.AuditLog;
import com.zl.ai.gladosclaw.security.RemoteApprovalCoordinator;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * BOT 远程审批命令的通道入口拦截器（FR-BOT-S06）。
 *
 * <p>审批命令必须在消息进入 {@code MessageBus} <b>之前</b>被消费掉，这样模型既看不到
 * 审批码，也无法生成或调用审批命令来自批准——这是"审批命令不可由 LLM 自己生成"
 * 这条约束的落地方式，而不是靠提示词约束。</p>
 *
 * <p>身份校验：只有<b>已配对</b>且属于 {@code ownerIds} / {@code allowFrom} 的发送者
 * 才能审批。非 owner 未配对用户发送的命令既不被当作审批处理，也不会继续走 Agent，
 * 避免"发个 /approve 试试"变成一次普通对话。</p>
 */
public final class BotApprovalCommandInterceptor {

    /** 支持中英文命令；审批码为去混淆字符集，长度有界。 */
    private static final Pattern COMMAND = Pattern.compile(
            "^/(approve|deny|批准|拒绝)\\s+([A-Za-z0-9]{4,32})$", Pattern.CASE_INSENSITIVE);

    /** 拦截结果：{@code handled} 为 true 时调用方必须终止本条消息的后续处理。 */
    public record Result(boolean handled, String reply) {
        public static Result notHandled() { return new Result(false, null); }
        static Result handled(String reply) { return new Result(true, reply); }
    }

    private BotApprovalCommandInterceptor() { }

    /**
     * 尝试拦截一条入站 BOT 消息。
     *
     * @param channelName 通道名（审计用）
     * @param senderId    发送者（服务端从插件规范化事件提取，不可伪造）
     * @param chatId      来源会话
     * @param content     消息正文
     * @param settings    通道 settings（ownerId / ownerIds / allowFrom 判定）
     * @param allowFrom   通道声明的允许来源
     * @param pairingStore 配对存储；为空时按未配对处理（保守拒绝）
     */
    public static Result intercept(String channelName, String senderId, String chatId, String content,
                                   Map<String, Object> settings, List<String> allowFrom,
                                   PairingStore pairingStore) {
        if (content == null) return Result.notHandled();
        Matcher matcher = COMMAND.matcher(content.trim());
        if (!matcher.matches()) return Result.notHandled();

        boolean approve = !"deny".equals(matcher.group(1).toLowerCase(Locale.ROOT))
                && !"拒绝".equals(matcher.group(1));
        String code = matcher.group(2);

        if (!isTrustedApprover(settings, allowFrom, pairingStore, channelName, senderId)) {
            AuditLog.denied("bot.remoteApproval.command", senderId, channelName,
                    "untrusted-approver", Map.of(
                            "channel", channelName,
                            "chatId", chatId == null ? "" : chatId,
                            "paired", false));
            // 已配对但非 owner：明确告知无权审批，且不进入 Agent
            return Result.handled("你没有该通道的审批权限：只有已配对且被配置为 owner 的身份可以审批。");
        }

        boolean recognized = RemoteApprovalCoordinator.getInstance()
                .resolve(code, channelName, chatId, senderId, approve);
        if (!recognized) {
            // 命令格式正确但审批码无效/过期/已消费：同样不进入 Agent
            return Result.handled("审批码无效、已过期或已被使用。请重新发起需要授权的操作。");
        }
        return Result.handled(approve ? "已批准本次操作。" : "已拒绝本次操作。");
    }

    /**
     * 是否为可信审批人：必须<b>同时</b>满足已配对与 owner/allowFrom 两个条件。
     */
    static boolean isTrustedApprover(Map<String, Object> settings, List<String> allowFrom,
                                     PairingStore pairingStore, String channelName, String senderId) {
        if (senderId == null || senderId.isBlank()) return false;
        boolean paired = pairingStore != null && pairingStore.isApproved(channelName, senderId);
        if (!paired) return false;
        if (isOwner(settings, senderId)) return true;
        return allowFrom != null && allowFrom.contains(senderId);
    }

    /** ownerIds / ownerId 判定，与 MessageRouter.isChannelOwner 同口径。 */
    static boolean isOwner(Map<String, Object> settings, String senderId) {
        if (settings == null || senderId == null) return false;
        if (stringList(settings.get("ownerIds")).contains(senderId)) return true;
        return Objects.equals(senderId, String.valueOf(settings.getOrDefault("ownerId", "")));
    }

    private static List<String> stringList(Object value) {
        if (!(value instanceof Collection<?> collection)) return List.of();
        return collection.stream().filter(item -> item != null && !String.valueOf(item).isBlank())
                .map(String::valueOf).toList();
    }
}
