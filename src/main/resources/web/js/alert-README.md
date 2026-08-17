# GLaDOS Web Console - Alert/Toast 使用指南

## 概述

本项目已提供统一的 alert/confirm/prompt 替代方案，适配亮色和暗色模式，无需使用原生的浏览器弹窗。

## 文件说明

- `alert.js` - 核心工具模块，提供统一的 API
- `alert-examples.js` - 详细的使用示例
- `modal.css` - 模态框样式（适配双主题）
- `toast.css` - Toast 通知样式（已存在）

## 快速开始

### 1. 引入脚本

`alert.js` 已在 `index.html` 中自动引入，无需额外配置。

```html
<script src="js/alert.js"></script>
```

### 2. 使用方式

#### 不需要用户确认（Toast 通知）

```javascript
// 成功提示
Alert.success('操作成功！');

// 错误提示
Alert.error('操作失败，请重试');

// 警告提示
Alert.warning('您的会话即将过期');

// 信息提示
Alert.info('新版本可用，是否更新？');

// 自定义显示时长
Alert.success('消息将在 5 秒后消失', 5000);
```

#### 需要用户确认（模态框）

```javascript
// 删除操作
const confirmed = await Alert.confirm('确定要删除吗？', '确认删除');
if (confirmed) {
    await deleteItem();
    Alert.success('删除成功');
}
```

#### 显示信息（模态框）

```javascript
// 成功信息
Alert.alert('操作已完成', '成功', '确定', 'success');

// 错误信息
Alert.alert('发生错误：' + errorMessage, '错误', '确定', 'error');

// 警告信息
Alert.alert('此操作可能需要较长时间', '提示', '确定', 'warning');
```

#### 获取用户输入（模态框）

```javascript
// 输入名称
const name = await Alert.prompt('请输入项目名称', '', '添加项目');
if (name !== null) {
    await addItem(name);
}
```

#### 自定义对话框（高级）

```javascript
showDialog({
    title: '配置参数',
    content: '<p>请输入配置信息</p>',
    showConfirm: true,
    showCancel: true,
    onConfirm: async () => {
        // 确认操作
    },
    onCancel: () => {
        // 取消操作
    }
});
```

## API 参考

### Alert 对象

| 方法 | 参数 | 说明 |
|------|------|------|
| `Alert.success(message, duration)` | message: 消息内容<br>duration: 显示时长 (ms) | 成功提示 (Toast) |
| `Alert.error(message, duration)` | message: 消息内容<br>duration: 显示时长 (ms) | 错误提示 (Toast) |
| `Alert.warning(message, duration)` | message: 消息内容<br>duration: 显示时长 (ms) | 警告提示 (Toast) |
| `Alert.info(message, duration)` | message: 消息内容<br>duration: 显示时长 (ms) | 信息提示 (Toast) |
| `Alert.confirm(message, title)` | message: 确认消息<br>title: 对话框标题 | 确认操作 (返回 Promise<boolean>) |
| `Alert.alert(message, title, okText, type)` | message: 消息内容<br>title: 对话框标题<br>okText: 确定按钮文字<br>type: 类型 (info/success/warning/error) | 显示信息 (模态框) |
| `Alert.prompt(message, defaultValue, title)` | message: 提示消息<br>defaultValue: 默认值<br>title: 对话框标题 | 输入提示 (返回 Promise<string|null>) |

### 独立函数

| 函数 | 说明 |
|------|------|
| `showToast(message, type, duration)` | 显示 Toast 通知 |
| `showConfirm(message, title, confirmText, cancelText)` | 显示确认对话框 |
| `showAlert(message, title, okText, type)` | 显示信息对话框 |
| `showPrompt(message, defaultValue, title, confirmText, cancelText)` | 显示输入对话框 |
| `showDialog(options)` | 显示自定义对话框 |

## 主题适配

所有弹窗和 Toast 都自动适配亮色和暗色模式：

- **亮色模式**：使用浅色背景和深色文字
- **暗色模式**：使用深色背景和绿色高亮（控制台风格）

## 最佳实践

1. **根据场景选择合适的方法**
   - 不需要用户操作：使用 Toast
   - 需要用户确认：使用模态框

2. **提供友好的提示文本**
   - 明确说明操作内容
   - 说明操作的后果

3. **处理异步操作**
   - 使用 async/await
   - 在长时间操作中显示加载提示

4. **保持一致性**
   - 使用统一的按钮文字
   - 遵循项目的视觉规范

## 示例代码

详细的使用示例请查看 `alert-examples.js` 文件。

## 兼容性

如果 `app` 对象未加载，系统会自动降级到原生方法：
- `Alert.confirm()` → `window.confirm()`
- `Alert.alert()` → `window.alert()`
- `Alert.prompt()` → `window.prompt()`

## 注意事项

1. 所有方法都返回 Promise（除了 Toast），需要使用 async/await
2. 输入框支持回车键确认和 ESC 键取消
3. 模态框支持点击遮罩层关闭
4. Toast 会自动隐藏，也可手动设置显示时长
