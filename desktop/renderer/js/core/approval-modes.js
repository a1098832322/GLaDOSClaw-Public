// 顶部全局审批与输入区本轮审批共用名称、说明；接口仍使用稳定的模式 ID。
// 三档（E1）：手动 / 自动 / 全自动。原「智能」档已删除，其「按风险分类放行低风险、
// 高风险确认」语义合并进「自动」档。
(function () {
    window.Desk.approvalModes = [
        { id: 'MANUAL', label: '手动', sub: '每项都确认', tip: '手动：涉及修改、命令等受限操作时逐项确认。' },
        { id: 'AUTO', label: '自动', sub: '范围内自治', tip: '自动：工作空间范围内的常规操作自动放行，高影响与规则外操作仍受约束。' },
        { id: 'FULL_AUTO', label: '全自动', sub: '全部自动放行', tip: '全自动：风险确认后，AI 与子 Agent 的授权请求全部自动放行。', danger: true },
    ];

    // 全自动固定为「允许外部」，自动固定为「仅工作空间」：范围跟随模式锁定，不能
    // 单独调整（§4.3，自动+允许外部等价于直接用全自动替代）。任何切换 approvalMode
    // 的入口（设置页、顶栏胶囊）都必须用这个映射把 fileAccess 一并写回后端——只在
    // UI 上禁用开关、不强制写回，会导致界面显示的锁定值和后端实际生效范围不一致。
    window.Desk.approvalModeScopeLock = function approvalModeScopeLock(mode) {
        if (mode === 'FULL_AUTO') return { forced: 'HOST_ACCESSIBLE', hint: '全自动模式下默认开放工作空间以外的目录，范围不可单独调整。' };
        if (mode === 'AUTO') return { forced: 'WORKSPACE_ONLY', hint: '自动模式下默认只能访问工作空间内的目录，范围不可单独调整。' };
        return null;
    };
})();
