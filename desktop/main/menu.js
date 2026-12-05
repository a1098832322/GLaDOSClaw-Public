// GLaDOS Desktop 原生菜单。显式定义 macOS 菜单，避免 Electron 默认菜单暴露运行时品牌和无关编辑项。

function applicationMenuTemplate({ platform = process.platform, onNewConversation, onOpenAssistant, onOpenHelp } = {}) {
    const file = {
        label: '文件',
        submenu: [
            { label: '新建对话', accelerator: 'CommandOrControl+N', click: () => onNewConversation && onNewConversation() },
            { type: 'separator' },
            { role: 'close', label: '关闭窗口' },
        ],
    };
    const edit = {
        label: '编辑',
        submenu: [
            { role: 'undo', label: '撤销' },
            { role: 'redo', label: '重做' },
            { type: 'separator' },
            { role: 'cut', label: '剪切' },
            { role: 'copy', label: '拷贝' },
            { role: 'paste', label: '粘贴' },
            { role: 'selectAll', label: '全选' },
        ],
    };
    const view = {
        label: '视图',
        submenu: [
            { role: 'togglefullscreen', label: '进入全屏' },
        ],
    };
    const windowMenu = {
        label: '窗口',
        submenu: [
            { role: 'minimize', label: '最小化' },
            { role: 'zoom', label: '缩放' },
            { role: 'close', label: '关闭窗口' },
            { type: 'separator' },
            { role: 'front', label: '将窗口置于最前' },
        ],
    };
    const help = {
        label: '帮助',
        submenu: [
            { label: '打开使用助手', accelerator: 'CommandOrControl+Shift+A', click: () => onOpenAssistant && onOpenAssistant() },
            { type: 'separator' },
            { label: '打开用户手册', click: () => onOpenHelp && onOpenHelp() },
        ],
    };

    if (platform !== 'darwin') return [file, edit, view, windowMenu, help];

    return [
        {
            label: 'GLaDOS',
            submenu: [
                { role: 'about', label: '关于 GLaDOS' },
                { type: 'separator' },
                { role: 'hide', label: '隐藏 GLaDOS' },
                { role: 'hideOthers', label: '隐藏其他' },
                { role: 'unhide', label: '显示全部' },
                { type: 'separator' },
                { role: 'quit', label: '退出 GLaDOS' },
            ],
        },
        file,
        edit,
        view,
        windowMenu,
        help,
    ];
}

function installApplicationMenu({ Menu, platform = process.platform, onNewConversation, onOpenAssistant, onOpenHelp } = {}) {
    if (!Menu || typeof Menu.buildFromTemplate !== 'function' || typeof Menu.setApplicationMenu !== 'function') return null;
    const menu = Menu.buildFromTemplate(applicationMenuTemplate({ platform, onNewConversation, onOpenAssistant, onOpenHelp }));
    Menu.setApplicationMenu(menu);
    return menu;
}

module.exports = { applicationMenuTemplate, installApplicationMenu };
