// GLaDOS Web Console - Mermaid Module

    /**
     * 初始化 Mermaid 图表渲染
     */
GLaDOSConsole.prototype.initMermaid = function () {
        this.renderMermaidCharts();
};

/** Loads Mermaid only after the current page actually contains a diagram. */
GLaDOSConsole.prototype.ensureMermaid = function () {
        if (typeof window.mermaid !== 'undefined') return Promise.resolve(window.mermaid);
        if (this._mermaidLoadPromise) return this._mermaidLoadPromise;

        this._mermaidLoadPromise = new Promise(function (resolve, reject) {
            var script = document.createElement('script');
            script.src = 'js/mermaid.min.js';
            script.async = true;
            script.onload = function () { resolve(window.mermaid); };
            script.onerror = function () { reject(new Error('Mermaid failed to load')); };
            document.head.appendChild(script);
        }).catch(function (error) {
            GLaDOSLogger.warn('Mermaid unavailable:', error.message);
            return null;
        });
        return this._mermaidLoadPromise;
};

GLaDOSConsole.prototype._initMermaidTheme = function () {
        if (typeof mermaid === 'undefined') return;
        var theme = document.body.classList.contains('dark-theme') ? 'dark' : 'default';
        mermaid.initialize({
            startOnLoad: false, theme: theme, securityLevel: 'loose',
            fontFamily: 'inherit', fontSize: 14,
            flowchart: { useMaxWidth: true, htmlLabels: true, curve: 'basis' },
            themeVariables: {
                primaryColor: theme === 'dark' ? '#2a2a2a' : '#f0f4ff',
                primaryTextColor: theme === 'dark' ? '#e0e7ff' : '#1e293b',
                primaryBorderColor: theme === 'dark' ? '#22d3ee' : '#6366f1',
                lineColor: theme === 'dark' ? '#666' : '#64748b',
                secondaryColor: theme === 'dark' ? '#1a1a1a' : '#ffffff',
                tertiaryColor: theme === 'dark' ? '#0a0a0a' : '#ffffff'
            }
        });
};

    /**
     * 渲染页面中的 Mermaid 图表
     */
GLaDOSConsole.prototype._getMermaidObserver = function () {
        if (this._mermaidObs) return this._mermaidObs;
        var self = this;
        this._mermaidObs = new IntersectionObserver(function (entries) {
            entries.forEach(function (entry) {
                if (entry.isIntersecting) {
                    self._renderSingleMermaid(entry.target);
                    self._mermaidObs.unobserve(entry.target);
                }
            });
        }, { rootMargin: '200px' });
        return this._mermaidObs;
};

GLaDOSConsole.prototype._renderSingleMermaid = function (el) {
        if (typeof mermaid === 'undefined') return;
        var code = el.getAttribute('data-mermaid-code');
        var isLang = el.hasAttribute('data-mermaid-processed');
        if (!code || code.trim().length === 0) return;

        mermaid.parse(code).then(function () {
            var safeId = 'mermaid' + Date.now() + Math.floor(Math.random() * 10000);
            return mermaid.render(safeId, code);
        }).then(function (result) {
            var svgDiv = document.createElement('div');
            svgDiv.style.cssText = 'display:flex;justify-content:center;margin:16px 0;';
            svgDiv.innerHTML = result.svg;
            var details = document.createElement('details');
            details.className = 'mermaid-source';
            details.innerHTML = '<summary>📝 Mermaid 源码</summary><pre><code'
                + (isLang ? ' class="language-mermaid"' : '') + '>'
                + app.escapeHtml(code) + '</code></pre>';
            el.innerHTML = '';
            el.appendChild(svgDiv);
            el.appendChild(details);
            if (isLang) el.classList.add('mermaid-container');
            el.setAttribute('data-mermaid-rendered', 'true');
            app.addMermaidClickHandler(svgDiv, code);
        }).catch(function (error) {
            GLaDOSLogger.error('Mermaid render error:', error);
            el.innerHTML = '<pre style="color:#ef4444;padding:8px;background:rgba(239,68,68,0.1);border-radius:4px;margin:0;">'
                + 'Mermaid 渲染失败：' + app.escapeHtml(error.message)
                + '<br>源码：<code>' + app.escapeHtml(code) + '</code></pre>';
            el.setAttribute('data-mermaid-rendered', 'true');
        });
};

GLaDOSConsole.prototype.renderMermaidCharts = function () {
        if (typeof mermaid === 'undefined') {
            var hasCandidates = document.querySelector('.mermaid, [class*="mermaid-"], pre > code.language-mermaid, pre > code.lang-mermaid');
            if (!hasCandidates) return;
            var self = this;
            this.ensureMermaid().then(function (loaded) {
                if (!loaded) return;
                self._initMermaidTheme();
                self.renderMermaidCharts();
            });
            return;
        }
        var obs = this._getMermaidObserver();
        document.querySelectorAll('.mermaid, [class*="mermaid-"]').forEach(function (el) {
            if (el.getAttribute('data-mermaid-rendered') || el.getAttribute('data-mermaid-queued')) return;
            var code = el.textContent || el.innerText;
            if (code && code.trim().length > 0) {
                el.setAttribute('data-mermaid-code', code.trim());
                el.setAttribute('data-mermaid-queued', 'true');
                obs.observe(el);
            }
        });
        this._detectMermaidBlocks();
};

    /**
     * 扫描 <pre><code> 块，识别 mermaid 并加入 IntersectionObserver 观察队列。
     * 不立即渲染，只有滚动到视口内时才渲染。
     */
GLaDOSConsole.prototype._detectMermaidBlocks = function () {
        var obs = this._getMermaidObserver();
        var codeBlocks = document.querySelectorAll('pre > code');
        codeBlocks.forEach(function (codeBlock) {
            var pre = codeBlock.parentElement;
            if (pre.getAttribute('data-mermaid-rendered') || pre.getAttribute('data-mermaid-queued')) return;
            var className = codeBlock.className || '';
            var code = codeBlock.textContent || '';
            if (!code.trim()) return;
            var isMermaid = className.includes('mermaid') ||
                            className.includes('language-mermaid') ||
                            className.includes('lang-mermaid');
            if (!isMermaid) {
                var trimmed = code.trim();
                var keywords = ['graph ','graphTD','graphLR','flowchart','flowchartTD','flowchartLR',
                    'sequenceDiagram','classDiagram','stateDiagram','stateDiagram-v2',
                    'gantt','pie','erDiagram','mindmap','requirementDiagram'];
                isMermaid = keywords.some(function (k) { return trimmed.startsWith(k); });
            }
            if (isMermaid) {
                pre.setAttribute('data-mermaid-queued', 'true');
                pre.setAttribute('data-mermaid-code', code);
                if (className.includes('mermaid') || className.includes('language-mermaid') || className.includes('lang-mermaid')) {
                    pre.setAttribute('data-mermaid-processed', 'true');
                }
                obs.observe(pre);
            }
        });
};
GLaDOSConsole.prototype.updateMermaidTheme = function () {
        if (typeof mermaid === 'undefined') return;
        this._initMermaidTheme();

        // 已渲染的块：从 data-mermaid-code 恢复原始 <pre><code>，清除标记
        document.querySelectorAll('[data-mermaid-rendered]').forEach(function (el) {
            var code = el.getAttribute('data-mermaid-code');
            var isLang = el.hasAttribute('data-mermaid-processed');
            if (code) {
                el.innerHTML = '<pre><code' + (isLang ? ' class="language-mermaid"' : '') + '>'
                    + app.escapeHtml(code) + '</code></pre>';
            }
            el.removeAttribute('data-mermaid-rendered');
        });
        // 未渲染的排队块：清除排队标记
        document.querySelectorAll('[data-mermaid-queued]').forEach(function (el) {
            el.removeAttribute('data-mermaid-queued');
        });

        // 断开旧 observer，新主题重新创建
        if (this._mermaidObs) {
            this._mermaidObs.disconnect();
            this._mermaidObs = null;
        }

        this.renderMermaidCharts();
};

    /**
     * 为 Mermaid SVG 添加点击事件，打开全屏预览
     * @param {HTMLElement} element - SVG 容器元素
     * @param {string} mermaidCode - Mermaid 代码
     */
GLaDOSConsole.prototype.addMermaidClickHandler = function (element, mermaidCode) {
        if (!element || !mermaidCode) return;
        
        // 查找 SVG 元素
        const svg = element.querySelector('svg');
        if (!svg) return;
        
        // 添加点击事件
        svg.style.cursor = 'pointer';
        svg.addEventListener('click', (e) => {
            e.preventDefault();
            e.stopPropagation();
            // 打开新标签页预览
            this.openMermaidPreview(mermaidCode);
        });
        
        // 添加悬停效果
        svg.addEventListener('mouseenter', () => {
            svg.style.opacity = '0.8';
        });
        svg.addEventListener('mouseleave', () => {
            svg.style.opacity = '1';
        });
};

    /**
     * 打开 Mermaid 图表全屏预览页面（模态框方式）
     * @param {string} mermaidCode - Mermaid 代码
     */
GLaDOSConsole.prototype.openMermaidPreview = function (mermaidCode) {
        if (typeof mermaid === 'undefined') {
            var self = this;
            this.ensureMermaid().then(function (loaded) {
                if (loaded) self.openMermaidPreview(mermaidCode);
            });
            return;
        }
        // 检查是否已存在预览模态框
        let modal = document.getElementById('mermaid-preview-modal');
        if (modal) {
            modal.remove();
        }
        
        // 创建模态框
        modal = document.createElement('div');
        modal.id = 'mermaid-preview-modal';
        modal.style.cssText = `
            position: fixed;
            top: 0;
            left: 0;
            width: 100vw;
            height: 100vh;
            background: rgba(255, 255, 255, 0.98);
            z-index: 999999;
            display: flex;
            flex-direction: column;
        `;
        
        // 关闭按钮
        const closeBtn = document.createElement('button');
        closeBtn.innerHTML = '&times;';
        closeBtn.className = 'mermaid-preview-close';
        closeBtn.style.cssText = `
            position: absolute;
            top: 20px;
            right: 30px;
            background: rgba(255, 255, 255, 0.9);
            color: #333;
            border: none;
            width: 50px;
            height: 50px;
            border-radius: 50%;
            cursor: pointer;
            font-size: 30px;
            font-weight: bold;
            display: flex;
            align-items: center;
            justify-content: center;
            transition: all 0.3s ease;
            z-index: 100000;
        `;
        closeBtn.onmouseenter = function() { this.style.background = '#fff'; };
        closeBtn.onmouseleave = function() { this.style.background = 'rgba(255, 255, 255, 0.9)'; };
        closeBtn.onclick = function() { modal.remove(); };
        
        // 容器
        const container = document.createElement('div');
        container.id = 'mermaid-preview-container';
        container.style.cssText = `
            flex: 1;
            width: 100%;
            height: 100%;
            display: flex;
            justify-content: center;
            align-items: center;
            transform-origin: center;
            transition: transform 0.1s ease-out;
            overflow: visible;
            cursor: grab;
        `;
        
        // SVG 容器
        const svgContainer = document.createElement('div');
        svgContainer.id = 'mermaid-preview-svg';
        svgContainer.className = 'mermaid';
        svgContainer.style.cssText = `
            max-width: 100%;
            max-height: 100%;
            filter: drop-shadow(0 10px 30px rgba(0, 0, 0, 0.3));
        `;
        
        // 底部控制栏
        const controls = document.createElement('div');
        controls.className = 'mermaid-preview-controls';
        controls.style.cssText = `
            position: absolute;
            bottom: 30px;
            left: 50%;
            transform: translateX(-50%);
            background: rgba(255, 255, 255, 0.95);
            padding: 12px 24px;
            border-radius: 50px;
            box-shadow: 0 10px 40px rgba(0, 0, 0, 0.2);
            display: flex;
            gap: 16px;
            align-items: center;
            z-index: 100000;
        `;
        
        const zoomOutBtn = document.createElement('button');
        zoomOutBtn.className = 'mermaid-preview-btn';
        zoomOutBtn.textContent = '− 缩小';
        zoomOutBtn.style.cssText = `
            background: #667eea;
            color: white;
            border: none;
            padding: 10px 20px;
            border-radius: 25px;
            cursor: pointer;
            font-size: 14px;
            font-weight: 600;
            transition: all 0.3s ease;
        `;
        zoomOutBtn.onmouseenter = function() { this.style.background = '#5568d3'; };
        zoomOutBtn.onmouseleave = function() { this.style.background = '#667eea'; };
        
        const zoomLevel = document.createElement('span');
        zoomLevel.className = 'mermaid-preview-zoom';
        zoomLevel.textContent = '100%';
        zoomLevel.style.cssText = `
            color: #333;
            font-weight: 600;
            min-width: 50px;
            text-align: center;
        `;
        
        const zoomInBtn = document.createElement('button');
        zoomInBtn.className = 'mermaid-preview-btn';
        zoomInBtn.textContent = '+ 放大';
        zoomInBtn.style.cssText = `
            background: #667eea;
            color: white;
            border: none;
            padding: 10px 20px;
            border-radius: 25px;
            cursor: pointer;
            font-size: 14px;
            font-weight: 600;
            transition: all 0.3s ease;
        `;
        zoomInBtn.onmouseenter = function() { this.style.background = '#5568d3'; };
        zoomInBtn.onmouseleave = function() { this.style.background = '#667eea'; };
        
        const downloadBtn = document.createElement('button');
        downloadBtn.className = 'mermaid-preview-btn';
        downloadBtn.textContent = '⬇ 下载 PNG';
        downloadBtn.style.cssText = `
            background: #10b981;
            color: white;
            border: none;
            padding: 10px 20px;
            border-radius: 25px;
            cursor: pointer;
            font-size: 14px;
            font-weight: 600;
            transition: all 0.3s ease;
        `;
        downloadBtn.onmouseenter = function() { this.style.background = '#059669'; };
        downloadBtn.onmouseleave = function() { this.style.background = '#10b981'; };
        
        // 组装
        controls.appendChild(zoomOutBtn);
        controls.appendChild(zoomLevel);
        controls.appendChild(zoomInBtn);
        controls.appendChild(downloadBtn);
        container.appendChild(svgContainer);
        modal.appendChild(closeBtn);
        modal.appendChild(container);
        modal.appendChild(controls);
        document.body.appendChild(modal);
        
        // 显示 5 秒提示
        const hint = document.createElement('div');
        hint.textContent = '🖱️ 鼠标左键拖拽移动 | 滚轮缩放 | × 或 ESC 关闭';
        hint.style.cssText = `
            position: fixed;
            top: 30px;
            left: 50%;
            transform: translateX(-50%);
            background: rgba(255, 255, 255, 0.95);
            color: #333;
            padding: 12px 28px;
            border-radius: 25px;
            font-size: 14px;
            font-weight: 600;
            z-index: 1000000;
            box-shadow: 0 8px 32px rgba(0, 0, 0, 0.3);
            animation: fadeInOut 5s ease-in-out;
            pointer-events: none;
        `;
        document.head.appendChild(Object.assign(document.createElement('style'), {
            innerText: `
                @keyframes fadeInOut {
                    0% { opacity: 0; transform: translate(-50%, -30px); }
                    15% { opacity: 1; transform: translate(-50%, 0); }
                    80% { opacity: 1; transform: translate(-50%, 0); }
                    100% { opacity: 0; transform: translate(-50%, -30px); }
                }
            `
        }));
        document.body.appendChild(hint);
        setTimeout(() => { hint.remove(); }, 5000);
        
        // 渲染图表
        let currentZoom = 1;
        let renderAttempted = false;
        
        // 拖拽功能
        let isDragging = false;
        let startX = 0;
        let startY = 0;
        let translateX = 0;
        let translateY = 0;
        
        // 添加拖拽事件监听
        container.addEventListener('mousedown', (e) => {
            // 如果点击的是按钮或链接，不触发拖拽
            if (e.target.tagName === 'BUTTON' || e.target.tagName === 'A') {
                return;
            }
            isDragging = true;
            startX = e.clientX - translateX;
            startY = e.clientY - translateY;
            container.style.cursor = 'grabbing';
            e.preventDefault();
        });
        
        document.addEventListener('mousemove', (e) => {
            if (!isDragging) return;
            e.preventDefault();
            translateX = e.clientX - startX;
            translateY = e.clientY - startY;
            container.style.transform = `translate(${translateX}px, ${translateY}px) scale(${currentZoom})`;
        });
        
        document.addEventListener('mouseup', () => {
            if (isDragging) {
                isDragging = false;
                container.style.cursor = 'grab';
            }
        });
        
        function renderChart() {
            if (renderAttempted) return;
            renderAttempted = true;
            
            if (typeof mermaid === 'undefined') {
                GLaDOSLogger.error('Mermaid library not loaded');
                setTimeout(renderChart, 100);
                return;
            }
            
            mermaid.initialize({
                startOnLoad: false,
                theme: document.body.classList.contains('dark-theme') ? 'dark' : 'default',
                securityLevel: 'loose',
                fontFamily: 'inherit',
                fontSize: 16,
                flowchart: {
                    useMaxWidth: false,
                    htmlLabels: true,
                    curve: 'basis'
                }
            });
            
            mermaid.render('mermaid-preview-' + Date.now(), mermaidCode)
                .then(({ svg }) => {
                    svgContainer.innerHTML = svg;
                    GLaDOSLogger.debug('Mermaid chart rendered successfully');
                    // 初始缩放适配屏幕
                    fitToScreen();
                })
                .catch(error => {
                    GLaDOSLogger.error('Mermaid render error:', error);
                    svgContainer.innerHTML = '<pre style="color: #ef4444; padding: 20px; font-size: 14px;">渲染失败：' + error.message + '</pre>';
                });
        }
        
        // 缩放功能
        function setZoom(zoom) {
            currentZoom = Math.max(0.1, Math.min(10, zoom)); // 最大缩放 1000%
            container.style.transform = 'scale(' + currentZoom + ')';
            zoomLevel.textContent = Math.round(currentZoom * 100) + '%';
        }
        
        // 自动适配屏幕（初始适配，确保图片完整显示）
        function fitToScreen() {
            const viewportWidth = window.innerWidth;
            const viewportHeight = window.innerHeight;
            const svg = svgContainer.querySelector('svg');
            if (!svg) return;
            
            const svgWidth = svg.clientWidth || 800;
            const svgHeight = svg.clientHeight || 600;
            
            // 计算适配屏幕的缩放比例（留出边距）
            const margin = 0.15; // 15% 边距，确保缩放时有空间
            const scaleX = (viewportWidth * (1 - margin)) / svgWidth;
            const scaleY = (viewportHeight * (1 - margin)) / svgHeight;
            const scale = Math.min(scaleX, scaleY); // 不超过 100%，确保图片完整显示
            
            currentZoom = Math.max(scale, 0.3); // 最小 30%
            container.style.transform = 'scale(' + currentZoom + ')';
            zoomLevel.textContent = Math.round(currentZoom * 100) + '%';
        }
        
        zoomInBtn.onclick = function() { setZoom(currentZoom + 0.1); };
        zoomOutBtn.onclick = function() { setZoom(currentZoom - 0.1); };
        
        // 下载 PNG 功能（参考 demo1.html 完整重写）
        downloadBtn.onclick = async function() {
            try {
                const svg = svgContainer.querySelector('svg');
                if (!svg) {
                    showToast('图表未加载，无法下载', 'error');
                    return;
                }
                // FR-UI-R01：SVG→Canvas 库（204KB）仅在导出时按需加载
                await self._loadScriptOnce('js:umd.js', 'js/umd.js');
                
                // 克隆 SVG 元素（参考 demo1.html）
                const clonedSvg = svg.cloneNode(true);
                
                // 【核心步骤】：修复 foreignObject 导致的文字丢失问题
                const foreignObjects = clonedSvg.querySelectorAll('foreignObject');
                foreignObjects.forEach(fo => {
                    // 提取 foreignObject 内部的文本
                    const textContent = fo.textContent.trim();
                    const x = fo.getAttribute('x') || 0;
                    const y = fo.getAttribute('y') || 0;
                    const width = fo.getAttribute('width');
                    const height = fo.getAttribute('height');
                    
                    // 创建原生 SVG <text> 标签替换 foreignObject
                    const svgText = document.createElementNS('http://www.w3.org/2000/svg', 'text');
                    svgText.setAttribute('x', parseFloat(x) + parseFloat(width) / 2);
                    svgText.setAttribute('y', parseFloat(y) + parseFloat(height) / 2 + 5); // +5 用于垂直居中微调
                    svgText.setAttribute('text-anchor', 'middle');
                    svgText.setAttribute('font-family', 'sans-serif, Arial');
                    svgText.setAttribute('font-size', '14px');
                    svgText.setAttribute('fill', '#333');
                    svgText.textContent = textContent;
                    
                    // 替换节点
                    fo.parentNode.replaceChild(svgText, fo);
                });
                
                // 序列化修复后的 SVG
                const serializer = new XMLSerializer();
                const svgString = serializer.serializeToString(clonedSvg);
                
                // 关键：使用 clientWidth/clientHeight 获取实际渲染尺寸（参考 demo1.html）
                const scale = 2; // 2 倍分辨率
                const canvas = document.createElement('canvas');
                const ctx = canvas.getContext('2d');
                canvas.width = svg.clientWidth * scale;
                canvas.height = svg.clientHeight * scale;
                ctx.scale(scale, scale);
                ctx.fillStyle = '#ffffff'; // 设置白色背景
                ctx.fillRect(0, 0, canvas.width, canvas.height);
                
                // 使用 Canvg 渲染
                const v = canvg.Canvg.fromString(ctx, svgString);
                await v.render();
                
                // 触发下载
                const link = document.createElement('a');
                link.download = 'mermaid-chart-' + Date.now() + '.png';
                link.href = canvas.toDataURL('image/png');
                document.body.appendChild(link);
                link.click();
                document.body.removeChild(link);
                
                showToast('下载成功！', 'success');
            } catch (err) {
                GLaDOSLogger.error('PNG 导出失败:', err);
                showToast('下载失败：' + err.message, 'error');
            }
        };
        
        // 辅助函数：显示提示
        function showToast(message, type) {
            const toast = document.getElementById('toastContainer');
            if (toast) {
                const toastEl = document.createElement('div');
                toastEl.className = `toast toast-${type}`;
                // 消息可能带异常文本，用 DOM API 写入而不是拼 HTML
                const iconEl = document.createElement('span');
                iconEl.className = 'toast-icon';
                iconEl.textContent = type === 'success' ? '✓' : '✕';
                const contentEl = document.createElement('span');
                contentEl.className = 'toast-content';
                contentEl.textContent = message;
                toastEl.append(iconEl, contentEl);
                toast.appendChild(toastEl);
                setTimeout(() => toastEl.remove(), 3000);
            }
        }
        
        // 鼠标滚轮缩放
        modal.addEventListener('wheel', (e) => {
            e.preventDefault();
            if (e.deltaY < 0) {
                setZoom(currentZoom + 0.1);
            } else {
                setZoom(currentZoom - 0.1);
            }
        }, { passive: false });
        
        // ESC 键关闭
        function escHandler(e) {
            if (e.key === 'Escape') {
                modal.remove();
                document.removeEventListener('keydown', escHandler);
            }
        }
        document.addEventListener('keydown', escHandler);
        
        // 开始渲染
        renderChart();
};
