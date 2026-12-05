// Apply the saved appearance before the page finishes parsing (FOUC prevention).
// Color scheme and minimal appearance are independent settings.
(function () {
    const APPEARANCE_KEY = 'glados_appearance';
    const validSchemes = new Set(['system', 'light', 'dark']);
    // 必须与 app-auth.js 的 normalizeAppearanceConfig 保持一致，
    // 否则首屏与运行时档位会不一致（FOUC 或档位跳变）。
    const validLuxuryLevels = new Set(['restrained', 'standard', 'opulent']);

    const normalize = (value) => {
        if (!value || typeof value !== 'object') return null;
        const colorScheme = validSchemes.has(value.colorScheme) ? value.colorScheme : null;
        if (!colorScheme || typeof value.minimalAppearance !== 'boolean') return null;
        const luxuryLevel = validLuxuryLevels.has(value.luxuryLevel) ? value.luxuryLevel : 'standard';
        return { version: 2, colorScheme, minimalAppearance: value.minimalAppearance, luxuryLevel };
    };

    const readAppearance = () => {
        // 新格式损坏/无法解析时，仍尝试读取旧 glados_theme 迁移，
        // 而不是直接回到 system 默认，避免坏 JSON 覆盖用户既有偏好。
        let stored = null;
        try {
            stored = window.localStorage.getItem(APPEARANCE_KEY);
        } catch (_) {
            // storage 被禁用：直接尝试旧值
        }
        if (stored) {
            let parsed = null;
            try {
                parsed = normalize(JSON.parse(stored));
            } catch (_) {
                // 新格式语法错误：落到旧值迁移
            }
            if (parsed) return parsed;
        }
        try {
            const legacy = window.localStorage.getItem('glados_theme');
            if (legacy === 'light') return { version: 2, colorScheme: 'light', minimalAppearance: false };
            if (legacy === 'dark') return { version: 2, colorScheme: 'dark', minimalAppearance: false };
            if (legacy === 'minimal') return { version: 2, colorScheme: 'light', minimalAppearance: true };
        } catch (_) {
            // A blocked storage area must not delay first paint.
        }
        return { version: 2, colorScheme: 'system', minimalAppearance: false };
    };

    const systemIsDark = () => {
        try {
            return Boolean(window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches);
        } catch (_) {
            return false;
        }
    };

    // 最终结果再过一次归一化：旧迁移/默认字面量没有 luxuryLevel，统一补齐为 standard。
    const appearance = normalize(readAppearance())
        || { version: 2, colorScheme: 'system', minimalAppearance: false, luxuryLevel: 'standard' };
    const resolved = appearance.colorScheme === 'system'
        ? (systemIsDark() ? 'dark' : 'light')
        : appearance.colorScheme;
    try {
        const root = document.documentElement;
        const favicon = document.getElementById('themeFavicon');
        root.classList.toggle('dark-theme', resolved === 'dark');
        root.classList.toggle('minimal-mode', appearance.minimalAppearance);
        root.classList.toggle('low-power', appearance.minimalAppearance);
        root.dataset.colorScheme = resolved;
        root.dataset.minimalAppearance = String(appearance.minimalAppearance);
        root.dataset.luxuryLevel = appearance.luxuryLevel;
        // 导航收起偏好：必须在首屏同步应用，否则内容区会先按 260px 让位再跳变。
        try {
            if (window.localStorage.getItem('glados_sidebar_collapsed') === '1') {
                root.classList.add('sidebar-collapsed');
            }
        } catch (_) {
            // 存储不可用时保持展开，不影响其余外观
        }
        if (favicon) favicon.href = resolved === 'dark'
            ? '/img/glados-logo.png?v=20260821a'
            : '/img/glados-logo-light.png?v=20260821a';
    } catch (error) {
        // A blocked DOM/storage area should not prevent the console from loading.
    }
})();
