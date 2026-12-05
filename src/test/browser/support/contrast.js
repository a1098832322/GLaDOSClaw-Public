'use strict';

/**
 * 按真实渲染结果测量文字对比度。
 *
 * 页面底色来自固定定位的 body::before（背景图）与 body::after（玻璃遮罩），
 * 祖先元素的 background-color 全是透明，所以只能对实际像素采样：
 * 先把目标元素的文字设为透明再截图，得到的就是它背后真实的叠加底色。
 */

const { decodePng, regionColor, contrastRatio, parseCssColor, composite } = require('./png');

const LARGE_TEXT_MIN_RATIO = 3;
const NORMAL_TEXT_MIN_RATIO = 4.5;

function isLargeText(style) {
    const size = parseFloat(style.fontSize) || 0;
    const weight = style.fontWeight === 'bold' ? 700 : (parseInt(style.fontWeight, 10) || 400);
    return size >= 24 || (size >= 18.66 && weight >= 700);
}

/**
 * @param {import('@playwright/test').Page} page
 * @param {string[]} selectors
 * @returns {Promise<Array>} 每项包含选择器、文本、底色、前景色、对比度与阈值
 */
async function measureTextContrast(page, selectors) {
    const targets = await page.evaluate(list => {
        const found = [];
        for (const selector of list) {
            document.querySelectorAll(selector).forEach((el, index) => {
                const text = (el.textContent || '').trim();
                if (!text) return;
                const rect = el.getBoundingClientRect();
                if (rect.width < 4 || rect.height < 4) return;
                if (rect.bottom < 0 || rect.top > window.innerHeight) return;
                const style = getComputedStyle(el);
                found.push({
                    selector,
                    index,
                    text: text.slice(0, 40),
                    color: style.color,
                    fontSize: style.fontSize,
                    fontWeight: style.fontWeight,
                    rect: { x: rect.x, y: rect.y, width: rect.width, height: rect.height }
                });
            });
        }
        return found;
    }, selectors);

    const results = [];
    for (const target of targets) {
        // 只隐藏文字颜色，保留元素自身的背景与装饰。
        const restore = await page.evaluate(({ selector, index }) => {
            const el = document.querySelectorAll(selector)[index];
            if (!el) return null;
            const previousColor = el.style.color;
            const previousShadow = el.style.textShadow;
            el.style.color = 'transparent';
            el.style.textShadow = 'none';
            return { previousColor, previousShadow };
        }, target);

        let background = null;
        try {
            const clip = {
                x: Math.max(0, Math.floor(target.rect.x)),
                y: Math.max(0, Math.floor(target.rect.y)),
                width: Math.max(1, Math.ceil(target.rect.width)),
                height: Math.max(1, Math.ceil(target.rect.height))
            };
            const png = await page.screenshot({ clip, animations: 'disabled' });
            background = regionColor(decodePng(png), { inset: 2 });
        } finally {
            if (restore) {
                await page.evaluate(({ selector, index, previousColor, previousShadow }) => {
                    const el = document.querySelectorAll(selector)[index];
                    if (!el) return;
                    el.style.color = previousColor;
                    el.style.textShadow = previousShadow;
                }, { selector: target.selector, index: target.index, ...restore });
            }
        }

        if (!background) continue;
        const foreground = parseCssColor(target.color);
        if (!foreground) continue;
        const composited = foreground.a >= 0.999 ? foreground : composite(foreground, background);
        const large = isLargeText(target);
        const ratio = contrastRatio(composited, background);
        results.push({
            selector: target.selector,
            text: target.text,
            background,
            foreground: composited,
            large,
            ratio: Math.round(ratio * 100) / 100,
            threshold: large ? LARGE_TEXT_MIN_RATIO : NORMAL_TEXT_MIN_RATIO,
            passes: ratio >= (large ? LARGE_TEXT_MIN_RATIO : NORMAL_TEXT_MIN_RATIO)
        });
    }
    return results;
}

/** 关键控件边界/焦点环对比度：取控件边框像素与其相邻背景像素比较。 */
async function measureBorderContrast(page, selector) {
    const measured = await page.evaluate(target => {
        const el = document.querySelector(target);
        if (!el) return null;
        const rect = el.getBoundingClientRect();
        const style = getComputedStyle(el);
        return {
            rect: { x: rect.x, y: rect.y, width: rect.width, height: rect.height },
            borderColor: style.borderTopColor,
            borderWidth: parseFloat(style.borderTopWidth) || 0,
            outlineColor: style.outlineColor,
            outlineWidth: parseFloat(style.outlineWidth) || 0,
            backgroundColor: style.backgroundColor
        };
    }, selector);

    if (!measured) return null;
    const border = parseCssColor(measured.borderColor);
    if (!border || border.a === 0 || measured.borderWidth === 0) return null;

    // 采样控件左侧外侧的背景像素作为相邻色。
    // 不采样正上方：输入框上方通常是 label 文字，中位数会被文字像素带偏。
    const rect = measured.rect;
    const useLeft = rect.x >= 8;
    const clip = useLeft
        ? {
            x: Math.max(0, Math.floor(rect.x) - 8),
            y: Math.max(0, Math.floor(rect.y) + 4),
            width: 6,
            height: Math.max(1, Math.ceil(rect.height) - 8)
        }
        : {
            x: Math.max(0, Math.floor(rect.x + 2)),
            y: Math.max(0, Math.floor(rect.y + rect.height) + 2),
            width: Math.max(1, Math.min(24, Math.ceil(rect.width) - 4)),
            height: 6
        };
    const png = await page.screenshot({ clip, animations: 'disabled' });
    const outside = regionColor(decodePng(png), { inset: 0 });
    if (!outside) return null;

    const composited = border.a >= 0.999 ? border : composite(border, outside);
    const ratio = contrastRatio(composited, outside);
    return { selector, border, outside, ratio: Math.round(ratio * 100) / 100, passes: ratio >= 3 };
}

module.exports = { measureTextContrast, measureBorderContrast, isLargeText };
