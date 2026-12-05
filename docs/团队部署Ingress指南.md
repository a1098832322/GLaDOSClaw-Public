# 团队部署 Ingress 指南（FR-TM-R05）

> 适用版本：GLaDOSClaw 2.5.x
> 原则：**一个 Gateway = 一个互信域**。互不信任的用户/组织必须各自部署独立
> Gateway（独立 OS 用户/主机），本项目不做多租户隔离。

---

## 1. 核心安全要求（不可妥协）

1. **Gateway 默认只绑定 loopback（127.0.0.1）**。禁止默认公网裸奔；
   非回环监听且未启用认证时启动校验直接拒绝（`GW-BIND-NOAUTH` critical）。
2. 团队访问必须经**身份感知入口**进入，推荐顺序：
   受信反向代理（Tailscale Serve）> Cloudflare Access > 共享密钥（仅小团队回退）。
3. 共享密钥只映射**单一 owner profile**；团队成员各自账号必须用身份 ingress 或
   用户名/密码多用户模式。
4. 反向代理必须在转发前**清除客户端伪造的身份头**（header 清除），再注入可信身份。

---

## 2. 模板一：Tailscale Serve（推荐）

Identity 直连（由 tailnet 身份兜底），适合内部团队。

```bash
# 在 Gateway 主机上（Gateway 保持 127.0.0.1:10086）
tailscale serve --bg --https=443 http://127.0.0.1:10086

# 团队成员通过 tailnet 名称访问：
# https://glados.<tailnet>.ts.net
```

要点：
- TLS 由 Tailscale 自动提供；WebSocket（聊天流式）随 HTTPS 反代自动支持。
- 可选配合 tailscale ACL 限制可访问身份。
- 此时团队用户建议使用用户名/密码多用户模式（TeamConfig.users），
  identitySource 填 `tailscale`（便于审计区分）。

## 3. 模板二：Cloudflare Access（身份感知反代）

```nginx
# 反向代理（示例 nginx）：只监听内网，转发到 Gateway
server {
  listen 10.0.0.5:8443 ssl;
  location / {
    # 1) 先清除客户端可伪造的身份头
    proxy_set_header X-Auth-Request-User "";
    # 2) 注入由 Cloudflare Access JWT 校验后的身份
    auth_request /_cloudflare_access_verify;
    auth_request_set $cf_user $upstream_http_x_cf_user;
    proxy_set_header X-Auth-Request-User $cf_user;
    proxy_pass http://127.0.0.1:10086;
  }
}
```

要点：
- 必须在 Gateway 前完成 Access JWT 校验（`Cf-Access-Jwt-Assertion`），
  不能只信任一个可伪造的 header。
- Gateway 仍绑定 127.0.0.1；对外的只有反代。
- 受信代理地址（CIDR）必须在配置中显式声明，直连伪造身份头一律拒绝。

## 4. 模板三：通用 HTTPS 反向代理（小团队）

```nginx
server {
  listen 443 ssl;
  location / {
    proxy_set_header X-Auth-Request-User "";   # 清除伪造头
    proxy_pass http://127.0.0.1:10086;
    proxy_http_version 1.1;
    proxy_set_header Upgrade $http_upgrade;    # WebSocket 支持
    proxy_set_header Connection "upgrade";
  }
}
```

要点：
- 适用最小部署；此时启用 Gateway 用户名/密码多用户认证。
- 安全审计（`glados security audit`）在"多人共用但仅密码登录"时会给出
  `TM-INGRESS-SHARED-SECRET` warning。

## 5. 密钥轮换 / 备份 / 紧急撤销

| 操作 | 步骤 |
|---|---|
| 密钥轮换 | 更新 `config.json` 中对应 Provider API Key / 用户密码哈希 → 重载 Gateway；旧会话由 AuthSessionStore TTL 自然失效 |
| 备份恢复 | 备份 `~/.glados/`（config.json、workspace/sessions、配对存储）；恢复后用 `glados status` 校验 |
| 紧急撤销 | `glados pairing revoke <channel> <userId>` 撤销配对；在控制台撤销用户会话；必要时临时 `enabled=false` 停用渠道 |
| 日志位置 | 遵循 logback 输出配置；审计事件以 `[security.audit]` 前缀输出 |

## 6. 审计联动

配置完成后运行 `glados security audit`（或 `GET /api/security/audit`），
授权配置可用 `glados security status` 查看当前模式、目录范围、命令规则与审计 AI，
确认不存在 `TM-INGRESS-SHARED-SECRET` / `GW-BIND-NOAUTH` 等告警。
互不信任的组织共用一个实例属于部署错误，审计无法弥补——必须拆分实例。
