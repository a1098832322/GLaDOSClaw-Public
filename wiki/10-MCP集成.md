# 10 MCP 集成

## 支持范围

`MCPManager` 实现 JSON-RPC MCP 客户端，支持三种传输：`stdio`、`sse` 和 `streamable-http`。全局开关为 `mcpServers.enabled`，每个服务器还必须单独设置 `enabled: true`。

初始化顺序为连接、`initialize` 握手、`notifications/initialized` 通知、`tools/list`。成功发现的每个远端工具会被包装为 `MCPTool` 并直接注册到 `ToolRegistry`，名称形如 `mcp_<server>_<tool>`，从而让模型直接调用。

## 配置示例

```json
{
  "mcpServers": {
    "enabled": true,
    "servers": [
      {
        "name": "filesystem",
        "type": "stdio",
        "command": "npx",
        "args": ["-y", "@modelcontextprotocol/server-filesystem", "/tmp"],
        "enabled": true,
        "timeout": 30000
      },
      {
        "name": "remote",
        "type": "streamable-http",
        "endpoint": "https://example.com/mcp",
        "apiKey": "...",
        "enabled": true,
        "timeout": 30000
      }
    ]
  }
}
```

`stdio` 需要 `command`，HTTP/SSE 需要 `endpoint`。`timeout` 单位为毫秒；`env` 可为 stdio 子进程补充环境变量。

## 生命周期和故障

启动失败只影响该服务器，其他启用服务器仍会继续初始化。`MCPManager` 记录服务器信息和健康状态；调用中发现断连时，`MCPTool` 可经管理器重连，并更新已注册工具的客户端。名称冲突应通过不同的服务器名解决。

Web 控制台提供 MCP 配置 CRUD 和 `POST /api/mcp/{name}/test` 测试入口。对于不可信远端 MCP，仍应按工具安全策略和网络边界评估其能力。
