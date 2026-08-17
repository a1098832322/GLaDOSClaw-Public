// GLaDOS Web Console - Alert/Toast 使用示例
// 本文件展示如何使用新的统一 alert 系统替代原生 alert/confirm/prompt

// ============================================
// 场景 1：不需要用户二次确认的操作（使用 Toast）
// ============================================

// 成功提示
Alert.success('操作成功！');
Alert.success('文件保存成功', 5000); // 自定义显示时长

// 错误提示
Alert.error('操作失败，请重试');
Alert.error('网络连接失败', 5000);

// 警告提示
Alert.warning('您的会话即将过期');

// 信息提示
Alert.info('新版本可用，是否更新？');

// 或者直接调用 showToast 函数
showToast('这是一条测试消息', 'info', 3000);

// ============================================
// 场景 2：需要用户二次确认的操作（使用模态框）
// ============================================

// 删除操作确认
async function deleteItem(id, name) {
    const confirmed = await Alert.confirm(
        `确定要删除 "${name}" 吗？此操作不可恢复。`,
        '确认删除',
        '删除',
        '取消'
    );
    
    if (confirmed) {
        // 执行删除操作
        await deleteFromServer(id);
        Alert.success('删除成功');
    }
}

// 退出确认
async function confirmExit() {
    const confirmed = await showConfirm(
        '您有未保存的更改，确定要退出吗？',
        '退出确认'
    );
    
    if (confirmed) {
        window.location.href = '/logout';
    }
}

// 批量操作确认
async function batchDelete(items) {
    const confirmed = await Alert.confirm(
        `确定要删除选中的 ${items.length} 个项目吗？`,
        '批量删除确认'
    );
    
    if (confirmed) {
        // 执行批量删除
        for (const item of items) {
            await deleteFromServer(item.id);
        }
        Alert.success(`已成功删除 ${items.length} 个项目`);
    }
}

// ============================================
// 场景 3：显示信息提示（使用模态框）
// ============================================

// 显示成功信息
Alert.alert('操作已完成', '成功', '确定', 'success');

// 显示错误信息
Alert.alert('发生错误：' + errorMessage, '错误', '确定', 'error');

// 显示警告信息
Alert.alert('此操作可能需要较长时间', '提示', '确定', 'warning');

// 显示普通信息
showAlert('这是一条普通提示信息', '系统提示', '好的', 'info');

// ============================================
// 场景 4：获取用户输入（使用 prompt）
// ============================================

// 重命名操作
async function renameItem(oldName) {
    const newName = await Alert.prompt(
        '请输入新名称',
        oldName,
        '重命名'
    );
    
    if (newName !== null && newName.trim() !== '') {
        // 执行重命名
        await renameOnServer(newName);
        Alert.success('重命名成功');
    }
}

// 添加新项
async function addItem() {
    const name = await showPrompt(
        '请输入项目名称',
        '',
        '添加项目'
    );
    
    if (name !== null) {
        // 执行添加
        await addNewItem(name);
        Alert.success('添加成功');
    }
}

// ============================================
// 场景 5：自定义对话框（高级用法）
// ============================================

// 显示包含表单的对话框
async function showConfigDialog() {
    showDialog({
        title: '配置参数',
        content: `
            <div class="form-group">
                <label>名称</label>
                <input type="text" id="configName" class="form-control" placeholder="请输入名称">
            </div>
            <div class="form-group">
                <label>值</label>
                <input type="number" id="configValue" class="form-control" placeholder="请输入值">
            </div>
        `,
        showConfirm: true,
        showCancel: true,
        confirmText: '保存',
        cancelText: '取消',
        onConfirm: async () => {
            const name = document.getElementById('configName').value;
            const value = document.getElementById('configValue').value;
            
            if (!name || !value) {
                Alert.error('请填写完整信息');
                return;
            }
            
            // 保存配置
            await saveConfig(name, value);
            Alert.success('配置已保存');
        },
        onCancel: () => {
            // 取消操作
        }
    });
}

// 显示复杂内容的对话框
async function showDetailsDialog(data) {
    showDialog({
        title: '详细信息',
        content: `
            <p><strong>ID:</strong> ${data.id}</p>
            <p><strong>名称:</strong> ${data.name}</p>
            <p><strong>创建时间:</strong> ${data.createdAt}</p>
            <p><strong>状态:</strong> 
                <span style="color: ${data.active ? 'var(--success)' : 'var(--error)'}">
                    ${data.active ? '启用' : '禁用'}
                </span>
            </p>
        `,
        showConfirm: false,
        showCancel: true,
        cancelText: '关闭'
    });
}

// ============================================
// 场景 6：链式调用和组合使用
// ============================================

// 保存前检查并确认
async function saveWithConfirmation() {
    // 先检查是否有更改
    const hasChanges = await checkChanges();
    
    if (hasChanges) {
        // 需要确认
        const confirmed = await Alert.confirm(
            '您有未保存的更改，确定要保存吗？',
            '保存确认'
        );
        
        if (confirmed) {
            // 执行保存
            await saveChanges();
            Alert.success('保存成功');
        }
    } else {
        // 直接保存
        await saveChanges();
        Alert.success('保存成功');
    }
}

// 删除前的多重确认
async function deleteWithConfirmation(id) {
    // 第一步：确认删除
    const step1 = await Alert.confirm(
        '确定要删除这个项目吗？',
        '删除确认'
    );
    
    if (!step1) return;
    
    // 第二步：输入项目名称确认（防误删）
    const projectName = await Alert.prompt(
        '请输入项目名称以确认删除',
        '',
        '二次确认'
    );
    
    if (projectName !== 'delete') {
        Alert.error('请输入正确的确认文本');
        return;
    }
    
    // 执行删除
    await deleteProject(id);
    Alert.success('删除成功');
}

// ============================================
// 场景 7：异步操作中的使用
// ============================================

// 异步删除
async function asyncDelete(id) {
    try {
        const confirmed = await showConfirm('确定要删除吗？');
        
        if (confirmed) {
            // 显示加载中
            const loadingToast = showToast('正在删除...', 'info', 0);
            
            // 执行删除
            await deleteApi(id);
            
            // 显示成功
            Alert.success('删除成功');
        }
    } catch (error) {
        Alert.error('删除失败：' + error.message);
    }
}

// 批量导入
async function batchImport(files) {
    // 显示确认
    const confirmed = await Alert.confirm(
        `确定要导入 ${files.length} 个文件吗？`,
        '批量导入确认'
    );
    
    if (!confirmed) return;
    
    // 逐个导入
    for (let i = 0; i < files.length; i++) {
        const file = files[i];
        showToast(`正在导入 ${i + 1}/${files.length}: ${file.name}`, 'info', 2000);
        
        await importFile(file);
    }
    
    Alert.success('所有文件导入成功');
}

// ============================================
// 最佳实践
// ============================================

/*
1. 根据场景选择合适的方法：
   - 不需要用户操作：使用 Alert.success/error/warning/info (Toast)
   - 需要用户确认：使用 Alert.confirm (模态框)
   - 需要显示信息：使用 Alert.alert (模态框)
   - 需要用户输入：使用 Alert.prompt (模态框)
   - 复杂场景：使用 showDialog (自定义模态框)

2. 提供友好的提示文本：
   - 明确说明操作内容
   - 说明操作的后果
   - 使用用户熟悉的语言

3. 处理异步操作：
   - 使用 async/await 处理 Promise
   - 在长时间操作中显示加载提示
   - 处理错误情况

4. 保持一致性：
   - 使用统一的按钮文字（确认/取消）
   - 使用统一的错误提示格式
   - 遵循项目的视觉规范

5. 提供降级方案：
   - 如果 app 未加载，自动降级到原生方法
   - 确保基本功能可用
*/
