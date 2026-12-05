/**
 * 浏览器回归用的 API 假数据。
 *
 * 目的：在不启动 Java 网关的前提下，让控制台渲染出“有数据”的终态，
 * 用于三主题控件状态、对比度、布局几何与长内容性能的测量。
 * 所有字段名与后端 handler 的序列化保持一致；字段缺失处按“未知”处理，
 * 不为了让界面好看而补后端不会返回的值。
 */

const PROVIDERS = [
    {
        name: 'openai',
        displayName: 'OpenAI',
        apiBase: 'https://api.openai.com/v1',
        apiKey: 'sk-abcdefghijklmnopqrstuvwxyz012345',
        authorized: true
    },
    {
        name: 'anthropic',
        displayName: 'Anthropic',
        apiBase: 'https://api.anthropic.com',
        apiKey: '',
        authorized: false
    },
    {
        name: 'deepseek',
        displayName: 'DeepSeek',
        apiBase: 'https://api.deepseek.com/v1',
        apiKey: 'sk-xxxxxxxxxxxxxxxxxxxxxxxx',
        authorized: true
    }
];

const MODELS = [
    {
        name: 'gpt-4o',
        provider: 'openai',
        model: 'gpt-4o',
        maxContextSize: 128000,
        maxConcurrency: 10,
        rpmLimit: 500,
        description: '多模态旗舰模型，支持图片输入与函数调用，适合作为默认对话模型。',
        authorized: true,
        supportsThinking: false,
        supportsVision: true
    },
    {
        name: 'claude-sonnet-5',
        provider: 'anthropic',
        model: 'claude-sonnet-5',
        maxContextSize: 200000,
        maxConcurrency: 5,
        rpmLimit: 300,
        description: '长上下文推理模型。' + '这是一段用于验证长描述换行与省略号处理的说明文字。'.repeat(6),
        authorized: true,
        supportsThinking: true,
        supportsVision: true
    }
];

const CRON_JOBS = [
    { id: 'job-1', name: '每日汇总', enabled: true, schedule: '0 9 * * *', message: '汇总昨天的会话并生成简报', nextRun: Date.now() + 3600_000 },
    { id: 'job-2', name: '周报', enabled: true, schedule: '30 18 * * 5', message: '生成本周进展周报', nextRun: Date.now() + 86400_000 },
    { id: 'job-3', name: '轮询', enabled: false, schedule: 'every 900s', message: '检查外部工具连通性' },
    { id: 'job-4', name: '月初归档', enabled: true, schedule: '15 3 1 * *', message: '每月初归档', nextRun: Date.now() + 7200_000 },
    // 工作日区间 + 步长：不在人类可读识别的常见形态内，应回退为“自定义计划”并保留原表达式
    { id: 'job-5', name: '值班提醒', enabled: true, schedule: '*/5 9-17 * * 1-5', message: '工作时间每 5 分钟提醒', nextRun: Date.now() + 300_000 }
];

const SKILLS = [
    { name: 'self-improving', description: '在自动进化周期里回顾最近的执行结果，把可复用的经验写回记忆。', source: 'builtin' },
    {
        name: 'skill-creator',
        description: '根据对话内容生成新的技能骨架。' + '这段说明刻意写得很长，用来验证卡片描述默认只显示若干行，并提供展开完整描述的入口。'.repeat(4),
        source: 'builtin'
    }
];

const SESSIONS = [
    { key: 'web:1757000000000:user-a', messageCount: 12, protected: false },
    { key: 'web:1757000100000:user-b', messageCount: 3, protected: false },
    { key: 'telegram:1757000200000:user-c', messageCount: 44, protected: true }
];

const TEAM_CONFIG = {
    enabled: true,
    defaultRole: 'member',
    providerAccountFallback: true,
    coAuthor: { enabled: false, emailDomain: 'example.com' },
    users: [
        { username: 'root', displayName: '管理员', role: 'owner', identitySource: 'password', enabled: true },
        { username: 'alice', displayName: 'Alice', role: 'member', identitySource: 'password', enabled: true },
        { username: 'bob', displayName: 'Bob', role: 'reviewer', identitySource: 'oidc', enabled: false }
    ],
    roles: {
        owner: { sessionsOthers: 'write', sandbox: 'inherit', scopes: ['operator.write'], agents: [] },
        member: { sessionsOthers: 'view', sandbox: 'inherit', scopes: [], agents: [] },
        reviewer: { sessionsOthers: 'view', sandbox: 'required', scopes: ['operator.read'], agents: ['code-reviewer'] }
    }
};

const WORKSPACE_FILES = [
    { name: 'SOUL.md', size: 4210, lastModified: Date.now() - 3600_000 },
    { name: 'IDENTITY.md', size: 1180, lastModified: Date.now() - 86400_000 },
    { name: 'TOOLS.md', size: 9230, lastModified: Date.now() - 172800_000 }
];

/** 长内容用例：100 轮对话 + 超长工具输出，用于滚动与流式性能基线。 */
function buildLongConversation(turns = 100) {
    const messages = [];
    for (let index = 0; index < turns; index += 1) {
        messages.push({ role: 'user', content: `第 ${index + 1} 个问题：请说明这一段配置的作用与影响范围。` });
        messages.push({
            role: 'assistant',
            content: '这是一段用于性能基线的回答文本。'.repeat(12)
                + `\n\n\`\`\`json\n{"turn": ${index + 1}, "tool": "read_file", "status": "ok"}\n\`\`\``
        });
    }
    return messages;
}

const FEEDBACK_ITEMS = [
    {
        id: 'fb-1',
        title: '通道配对偶发失败',
        content: '在弱网环境下配对二维码刷新后失效。',
        reporter: 'alice',
        version: '2.5.0',
        isPublic: true,
        status: 'open',
        createdAt: '2026-09-10T10:00:00Z'
    }
];

/**
 * 安装统一的路由假数据。unknown 路径返回空对象，避免页面卡在“正在加载”。
 */
async function installApiFixtures(page, overrides = {}) {
    const fixtures = {
        '/api/auth/check': { authenticated: true, authEnabled: false },
        '/api/providers': PROVIDERS,
        '/api/models': MODELS,
        '/api/config/model': { provider: 'openai', model: 'gpt-4o', visionModel: '' },
        // 与后端 GET /api/config/agent 返回字段保持一致：工作空间为 workspace。
        '/api/config/agent': { workspace: '/app/working', feedbackServerUrl: '' },
        '/api/token-stats': {
            totalPromptTokens: 128000,
            totalCompletionTokens: 32000,
            byModel: [{ provider: 'openai', model: 'gpt-4o', promptTokens: 90000, completionTokens: 20000, callCount: 42 }],
            byDate: [{ date: '2026-09-10', promptTokens: 38000, completionTokens: 12000, callCount: 11 }]
        },
        '/api/team/config': TEAM_CONFIG,
        '/api/teams': { teams: [] },
        '/api/cron': CRON_JOBS,
        '/api/sessions': SESSIONS,
        '/api/skill-marketplace/config': { source: 'clawhub', customUrl: '' },
        '/api/skill-marketplace/skills': [{
            id: 'review-helper', name: 'review-helper', version: '1.0.0',
            description: '用于验证技能市场卡片材质与布局的示例技能。',
            author: 'GLaDOS', tags: ['review'], status: 'not_installed', source: 'clawhub'
        }],
        '/api/skills': SKILLS,
        '/api/plugins': { plugins: [], nodeAvailable: true },
        '/api/plugins/marketplace': [],
        '/api/mcp': { enabled: true, servers: [] },
        '/api/agents': { agents: [] },
        '/api/channels': [],
        '/api/feedback': FEEDBACK_ITEMS,
        '/api/feedback/all': { list: FEEDBACK_ITEMS },
        '/api/feedback/version': { version: '2.5.0' },
        '/api/memory': { stats: {}, dreaming: {}, schedule: {}, excludedSessions: [], capabilities: {}, diary: [] },
        '/api/memory/candidates': [],
        '/api/workspace/files': WORKSPACE_FILES,
        '/api/workspace/files/SOUL.md': { content: '# SOUL\n\n这是工作空间文件的示例内容。\n' },
        '/api/update/status': {
            currentVersion: '2.5.0',
            updateAvailable: false,
            downloading: false,
            downloaded: false
        },
        '/api/reflection/proposals': { proposals: [] },
        '/api/reflection/health': [],
        '/api/reflection/prompt-variants': [],
        // 会话当前轮次：默认没有轮次（空集合不是错误）。
        '/api/turns/current': { schemaVersion: '1', hasTurn: false, state: 'NONE' },
        '/api/subagents': [],
        '/api/collaborations': [],
        // 向量库通用接入抽象（§4.11/§4.12）：默认只注册 qdrant，描述符驱动字段渲染。
        '/api/knowledge-base/store/types': [
            {
                type: 'qdrant',
                displayName: 'Qdrant',
                group: 'SELF_HOSTED',
                fields: [
                    { key: 'url', label: 'URL', kind: 'URL', required: true, help: '例如 http://127.0.0.1:6333' },
                    { key: 'apiKey', label: 'API Key', kind: 'SECRET', required: false },
                    { key: 'collectionPrefix', label: '集合前缀', kind: 'TEXT', required: false, defaultValue: 'glados_' }
                ],
                capabilities: { scroll: true, discover: true, readAfterWrite: true, maxBatchSize: 100, maxTopK: 1000, maxDimension: 65536 }
            }
        ],
        '/api/knowledge-base/store/discover': [],
        ...overrides
    };

    await page.route('**/api/**', route => {
        const pathname = new URL(route.request().url()).pathname;
        const body = fixtures[pathname];
        // 覆盖值可以是函数，用于模拟“先成功后失败”等状态变化。
        if (typeof body === 'function') return body(route);
        return route.fulfill({
            status: 200,
            contentType: 'application/json',
            body: JSON.stringify(body === undefined ? {} : body)
        });
    });
}

module.exports = {
    PROVIDERS,
    MODELS,
    CRON_JOBS,
    SKILLS,
    SESSIONS,
    TEAM_CONFIG,
    WORKSPACE_FILES,
    FEEDBACK_ITEMS,
    buildLongConversation,
    installApiFixtures
};
