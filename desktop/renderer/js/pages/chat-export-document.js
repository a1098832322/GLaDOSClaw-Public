// Called only in the isolated export window. It has no preload, credentials, or network access.
(function () {
    const { h } = window.Desk.ui;
    window.renderChatExport = async (payload) => {
        document.title = payload.title;
        const root = document.getElementById('exportDocument');
        root.replaceChildren(h('h1.export-heading', payload.title),
            h('div.export-meta', `GLaDOS · ${payload.messages.length} 条消息`));
        payload.messages.forEach((message) => {
            const user = message.role === 'user';
            const content = h('div.export-content', { class: user ? 'user' : 'md' });
            if (user) content.textContent = message.content;
            else {
                content.innerHTML = window.Desk.md.render(message.content);
                content.querySelectorAll('img').forEach((image) => {
                    const source = image.getAttribute('data-api-src') || image.getAttribute('src') || '';
                    const data = payload.assets[source] || (/^data:image\/(png|jpeg|gif|webp);base64,/i.test(source) ? source : '');
                    image.removeAttribute('data-api-src');
                    if (data) image.src = data;
                    else image.replaceWith(h('span.export-attachment', image.alt || '图片未包含在导出中'));
                });
            }
            const stamp = new Date(message.createdAt);
            const time = message.createdAt && !Number.isNaN(stamp.getTime()) ? stamp.toLocaleString('zh-CN', { hour12: false }) : '';
            const card = h('article.export-message', { class: message.role },
                h('header', h('strong', user ? '用户' : 'GLaDOS'), time ? h('time', time) : null), content);
            message.attachments.forEach((attachment) => {
                card.appendChild(attachment.data ? h('img', { src: attachment.data, alt: attachment.name })
                    : h('p.export-attachment', '附件：' + attachment.name));
            });
            root.appendChild(card);
        });
        await document.fonts.ready;
        await Promise.all([...root.querySelectorAll('img')].map((image) => image.decode()));
        // A frame after image/font layout ensures full-height screenshots include the final row.
        await new Promise((resolve) => requestAnimationFrame(() => requestAnimationFrame(resolve)));
        return { width: document.documentElement.scrollWidth, height: Math.ceil(root.getBoundingClientRect().height) };
    };
})();
