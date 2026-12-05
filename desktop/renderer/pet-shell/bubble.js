(function () {
    const content = document.getElementById('content');
    let initialized = false;
    window.petBubble.onText((text) => {
        const atBottom = initialized && content.scrollHeight - content.scrollTop - content.clientHeight < 24;
        content.innerHTML = window.Desk.md.render(String(text || ''));
        content.querySelectorAll('img').forEach((image) => image.replaceWith(document.createTextNode(image.alt || '[图片]')));
        content.querySelectorAll('a[href]').forEach((link) => {
            if (!/^https?:\/\//i.test(link.getAttribute('href'))) link.removeAttribute('href');
        });
        if (atBottom) content.scrollTop = content.scrollHeight;
        initialized = true;
    });
    content.addEventListener('click', (event) => {
        const link = event.target.closest('a[href]');
        if (!link) return;
        event.preventDefault();
        window.petBubble.openLink(link.getAttribute('href')).catch(() => {});
    });
    document.getElementById('close').addEventListener('click', () => window.petBubble.close().catch(() => {}));
    document.body.addEventListener('mouseenter', () => window.petBubble.hover(true).catch(() => {}));
    document.body.addEventListener('mouseleave', () => window.petBubble.hover(false).catch(() => {}));
})();
