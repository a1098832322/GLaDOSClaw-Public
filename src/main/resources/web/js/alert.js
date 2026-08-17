// GLaDOS Web Console - Alert/Toast Utility Module
// 提供统一的 alert/confirm/prompt 替代方案

/**
 * 显示 Toast 通知（用于不需要用户二次确认的场景）
 * @param {string} message - 消息内容
 * @param {string} type - 类型：success, error, warning, info
 * @param {number} duration - 显示时长（毫秒），默认 3000ms
 */
function showToast(message, type = 'info', duration = 3000) {
    if (typeof app !== 'undefined' && app.showToast) {
        app.showToast(message, type, duration);
    }
}

/**
 * 显示确认对话框（替代原生 confirm）
 * @param {string} message - 确认消息
 * @param {string} title - 对话框标题，默认"确认操作"
 * @param {string} confirmText - 确认按钮文字，默认"确认"
 * @param {string} cancelText - 取消按钮文字，默认"取消"
 * @returns {Promise<boolean>} 用户是否确认
 */
async function showConfirm(message, title = '确认操作', confirmText = '确认', cancelText = '取消') {
    if (typeof app !== 'undefined' && app.customConfirm) {
        return await app.customConfirm(message, title, confirmText, cancelText);
    }
    // 降级方案：使用原生 confirm
    return window.confirm(message);
}

/**
 * 显示信息对话框（替代原生 alert）
 * @param {string} message - 消息内容
 * @param {string} title - 对话框标题，默认"提示"
 * @param {string} okText - 确定按钮文字，默认"确定"
 * @param {string} type - 消息类型：info, success, warning, error
 */
function showAlert(message, title = '提示', okText = '确定', type = 'info') {
    if (typeof app !== 'undefined' && app.customAlert) {
        app.customAlert(message, title, okText, type);
    } else {
        // 降级方案：使用原生 alert
        window.alert(message);
    }
}

/**
 * 显示输入对话框（替代原生 prompt）
 * @param {string} message - 输入提示消息
 * @param {string} defaultValue - 默认值
 * @param {string} title - 对话框标题，默认"输入"
 * @param {string} confirmText - 确认按钮文字，默认"确认"
 * @param {string} cancelText - 取消按钮文字，默认"取消"
 * @returns {Promise<string|null>} 用户输入的内容，取消则返回 null
 */
async function showPrompt(message, defaultValue = '', title = '输入', confirmText = '确认', cancelText = '取消') {
    if (typeof app !== 'undefined' && app.customPrompt) {
        return await app.customPrompt(message, defaultValue, title, confirmText, cancelText);
    }
    // 降级方案：使用原生 prompt
    return window.prompt(message, defaultValue);
}

/**
 * 显示自定义对话框（通用方法）
 * @param {Object} options - 配置选项
 * @param {string} options.title - 对话框标题
 * @param {string} options.content - 对话框内容（HTML 或文本）
 * @param {boolean} options.showConfirm - 是否显示确认按钮，默认 false
 * @param {boolean} options.showCancel - 是否显示取消按钮，默认 true
 * @param {string} options.confirmText - 确认按钮文字
 * @param {string} options.cancelText - 取消按钮文字
 * @param {Function} options.onConfirm - 确认回调函数
 * @param {Function} options.onCancel - 取消回调函数
 */
function showDialog(options) {
    if (typeof app !== 'undefined' && app.customDialog) {
        app.customDialog(options);
    } else {
        console.error('Dialog not supported. Please update the application.');
    }
}

// 快捷方法：根据不同场景自动选择
const Alert = {
    /**
     * 成功提示（Toast）
     */
    success: function(message, duration = 3000) {
        showToast(message, 'success', duration);
    },

    /**
     * 错误提示（Toast）
     */
    error: function(message, duration = 3000) {
        showToast(message, 'error', duration);
    },

    /**
     * 警告提示（Toast）
     */
    warning: function(message, duration = 3000) {
        showToast(message, 'warning', duration);
    },

    /**
     * 信息提示（Toast）
     */
    info: function(message, duration = 3000) {
        showToast(message, 'info', duration);
    },

    /**
     * 确认操作（需要用户二次确认）
     */
    confirm: async function(message, title) {
        return await showConfirm(message, title);
    },

    /**
     * 信息提示（模态框）
     */
    alert: function(message, title, type) {
        showAlert(message, title, '确定', type || 'info');
    },

    /**
     * 输入提示
     */
    prompt: async function(message, defaultValue, title) {
        return await showPrompt(message, defaultValue, title);
    }
};

// 导出到全局
window.Alert = Alert;
window.showToast = showToast;
window.showConfirm = showConfirm;
window.showAlert = showAlert;
window.showPrompt = showPrompt;
window.showDialog = showDialog;
