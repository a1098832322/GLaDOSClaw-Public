(function () {
    function upgradeHelpTips(root) {
        if (!root || root.nodeType !== Node.ELEMENT_NODE && root.nodeType !== Node.DOCUMENT_NODE) return;

        var tips = root.matches && root.matches('.help-tip[title]')
            ? [root]
            : root.querySelectorAll('.help-tip[title]');

        tips.forEach(function (tip) {
            var message = tip.getAttribute('title');
            if (!message) return;

            tip.dataset.tooltip = message;
            tip.setAttribute('aria-label', message);
            tip.setAttribute('tabindex', '0');
            tip.removeAttribute('title');
            var positionTooltip = function () {
                var rect = tip.getBoundingClientRect();
                var width = Math.min(300, window.innerWidth - 32);
                var left = Math.max(16, Math.min(rect.left, window.innerWidth - width - 16));
                var top = rect.top - 8;
                if (rect.right > window.innerWidth - width - 16) {
                    tip.dataset.tooltipPlacement = 'left';
                }
                if (rect.top < 90) {
                    top = rect.bottom + 8;
                    if (tip.dataset.tooltipPlacement !== 'left') tip.dataset.tooltipPlacement = 'bottom';
                } else if (tip.dataset.tooltipPlacement !== 'left') {
                    tip.dataset.tooltipPlacement = 'top';
                }
                tip.style.setProperty('--help-tip-left', left + 'px');
                tip.style.setProperty('--help-tip-top', top + 'px');
            };
            tip.addEventListener('mouseenter', positionTooltip);
            tip.addEventListener('focus', positionTooltip);
            tip.addEventListener('mouseleave', function () { delete tip.dataset.tooltipPlacement; });
            tip.addEventListener('blur', function () { delete tip.dataset.tooltipPlacement; });
        });
    }

    function initialize() {
        upgradeHelpTips(document);
        new MutationObserver(function (records) {
            records.forEach(function (record) {
                record.addedNodes.forEach(upgradeHelpTips);
            });
        }).observe(document.body, { childList: true, subtree: true });
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', initialize, { once: true });
    } else {
        initialize();
    }
})();
