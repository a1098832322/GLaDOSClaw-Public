// GLaDOS Web Console - User Guide

GLaDOSConsole.prototype.loadGuidePage = async function () {
    const navigation = document.getElementById('guideNavigation');
    const content = document.getElementById('guideArticleContent');
    const scrollHost = document.getElementById('guideArticleScroll');
    if (!navigation || !content || !scrollHost) return;

    const guidePath = '/docs/user_guide.md';
    const state = { activePath: guidePath, guideSource: '', articles: new Map() };

    const fetchMarkdown = async (path) => {
        if (state.articles.has(path)) return state.articles.get(path);
        const response = await fetch(encodeURI(path));
        if (!response.ok) throw new Error(`无法加载文档（${response.status}）`);
        const markdown = await response.text();
        state.articles.set(path, markdown);
        return markdown;
    };

    const parseNavigation = (source) => {
        const index = source.match(/## 索引\s*\n([\s\S]*?)\n---/);
        if (!index) return [];
        const groups = [];
        let group = null;
        index[1].split('\n').forEach((line) => {
            const match = line.match(/^(\s*)-\s+(.*)$/);
            if (!match) return;
            const depth = match[1].replace(/\t/g, '  ').length;
            const link = match[2].match(/^\[([^\]]+)\]\((wiki\/[^)]+\.md)\)$/);
            if (!link && depth === 0) {
                group = { label: match[2], articles: [] };
                groups.push(group);
            } else if (link) {
                if (!group) {
                    group = { label: '', articles: [] };
                    groups.push(group);
                }
                group.articles.push({ label: link[1], path: `/docs/${link[2]}` });
            }
        });
        return groups;
    };

    const createNavigation = (groups) => {
        navigation.replaceChildren();
        const overview = document.createElement('button');
        overview.type = 'button';
        overview.className = 'guide-navigation-item is-active';
        overview.dataset.path = guidePath;
        overview.textContent = '指南概览';
        navigation.appendChild(overview);

        groups.forEach((group) => {
            if (group.label) {
                const heading = document.createElement('div');
                heading.className = 'guide-navigation-group';
                heading.textContent = group.label;
                navigation.appendChild(heading);
            }
            group.articles.forEach((article) => {
                const item = document.createElement('button');
                item.type = 'button';
                item.className = 'guide-navigation-item';
                item.dataset.path = article.path;
                item.textContent = article.label;
                navigation.appendChild(item);
            });
        });
    };

    const updateOutline = () => {
        const outline = document.getElementById('guideOutline');
        if (!outline) return;
        outline.replaceChildren();
        const headings = Array.from(content.querySelectorAll('h2, h3'));
        headings.forEach((heading, index) => {
            heading.id = `guide-heading-${index}`;
            const item = document.createElement('button');
            item.type = 'button';
            item.className = 'guide-outline-item';
            item.dataset.level = heading.tagName.slice(1);
            item.dataset.target = heading.id;
            item.textContent = heading.textContent;
            outline.appendChild(item);
        });
    };

    const resolveGuidePath = (href, currentPath) => {
        const path = href.split('#')[0];
        if (/^wiki\/[^/]+\.md$/.test(path)) return `/docs/${path}`;
        if (currentPath.startsWith('/docs/wiki/') && /^[^/?]+\.md$/.test(path)) {
            return `/docs/wiki/${path}`;
        }
        return '';
    };

    const renderMarkdown = (markdown, path) => {
        const overviewSource = path === guidePath && /## 正文\s*/.test(markdown)
            ? `# GLaDOS Claw 用户指南\n\n${markdown.split(/## 正文\s*/)[1]}`
            : markdown;
        if (typeof marked === 'undefined') throw new Error('Markdown 渲染组件未加载');
        content.innerHTML = marked.parse(overviewSource);
        content.dataset.guidePath = path;
        content.querySelectorAll('img[src^="docs/guide-images/"]').forEach((image) => {
            image.setAttribute('src', '/' + image.getAttribute('src'));
        });
        content.querySelectorAll('a').forEach((link) => {
            const linkedPath = resolveGuidePath(link.getAttribute('href') || '', path);
            if (!linkedPath) return;
            // Keep the rendered address valid even if a browser follows the link before JS handles the click.
            link.dataset.guidePath = linkedPath;
            link.setAttribute('href', linkedPath);
        });
        updateOutline();
        scrollHost.scrollTop = 0;
    };

    const showArticle = async (path) => {
        try {
            state.activePath = path;
            navigation.querySelectorAll('.guide-navigation-item').forEach((item) => {
                const active = item.dataset.path === path;
                item.classList.toggle('is-active', active);
                item.setAttribute('aria-current', active ? 'page' : 'false');
            });
            this.renderDataState(content, 'loading', { detail: '正在读取用户手册…' });
            renderMarkdown(await fetchMarkdown(path), path);
        } catch (error) {
            GLaDOSLogger.error('Failed to load user guide:', error);
            this.renderDataState(content, 'error', {
                detail: error.message || '用户手册加载失败',
                onRetry: () => showArticle(path)
            });
        }
    };

    navigation.addEventListener('click', (event) => {
        const item = event.target.closest('.guide-navigation-item[data-path]');
        if (item) showArticle(item.dataset.path);
    });

    // Event delegation catches every Markdown link, including links rendered after a chapter switch.
    content.addEventListener('click', (event) => {
        const link = event.target.closest('a');
        if (!link || !content.contains(link)) return;
        const linkedPath = link.dataset.guidePath ||
            resolveGuidePath(link.getAttribute('href') || '', content.dataset.guidePath || '');
        if (!linkedPath) return;
        event.preventDefault();
        showArticle(linkedPath);
    });

    document.getElementById('guideOutline')?.addEventListener('click', (event) => {
        const item = event.target.closest('.guide-outline-item[data-target]');
        const heading = item && document.getElementById(item.dataset.target);
        if (heading) heading.scrollIntoView({ block: 'start', behavior: document.body.classList.contains('low-power') ? 'auto' : 'smooth' });
    });

    try {
        state.guideSource = await fetchMarkdown(guidePath);
        createNavigation(parseNavigation(state.guideSource));
        renderMarkdown(state.guideSource, guidePath);
    } catch (error) {
        GLaDOSLogger.error('Failed to initialize user guide:', error);
        this.renderDataState(content, 'error', {
            detail: error.message || '用户手册加载失败',
            onRetry: () => showArticle(guidePath)
        });
    }
};
