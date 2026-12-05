'use strict';

/**
 * 极简 PNG 解码：只支持 Playwright 截图会产出的格式（8 位、非隔行、RGB/RGBA）。
 * 之所以自己解码而不是引入图像库：对比度必须按“实际叠加后的背景像素”测量，
 * 而页面底色来自固定定位的 body::before 图片与 body::after 玻璃遮罩，
 * 单纯遍历祖先元素的 background-color 拿不到真实底色。
 */

const zlib = require('zlib');

const PNG_SIGNATURE = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);

function paeth(a, b, c) {
    const p = a + b - c;
    const pa = Math.abs(p - a);
    const pb = Math.abs(p - b);
    const pc = Math.abs(p - c);
    if (pa <= pb && pa <= pc) return a;
    if (pb <= pc) return b;
    return c;
}

function decodePng(buffer) {
    if (!buffer || buffer.length < 8 || !buffer.subarray(0, 8).equals(PNG_SIGNATURE)) {
        throw new Error('不是有效的 PNG 数据');
    }
    let offset = 8;
    let width = 0;
    let height = 0;
    let bitDepth = 0;
    let colorType = 0;
    let interlace = 0;
    const idatChunks = [];

    while (offset < buffer.length) {
        const length = buffer.readUInt32BE(offset);
        const type = buffer.toString('ascii', offset + 4, offset + 8);
        const data = buffer.subarray(offset + 8, offset + 8 + length);
        if (type === 'IHDR') {
            width = data.readUInt32BE(0);
            height = data.readUInt32BE(4);
            bitDepth = data.readUInt8(8);
            colorType = data.readUInt8(9);
            interlace = data.readUInt8(12);
        } else if (type === 'IDAT') {
            idatChunks.push(data);
        } else if (type === 'IEND') {
            break;
        }
        offset += 12 + length;
    }

    if (bitDepth !== 8) throw new Error(`暂不支持位深 ${bitDepth}`);
    if (interlace !== 0) throw new Error('暂不支持隔行 PNG');
    const channels = colorType === 6 ? 4 : colorType === 2 ? 3 : 0;
    if (!channels) throw new Error(`暂不支持颜色类型 ${colorType}`);

    const raw = zlib.inflateSync(Buffer.concat(idatChunks));
    const stride = width * channels;
    const pixels = Buffer.alloc(height * stride);

    let rawOffset = 0;
    for (let y = 0; y < height; y += 1) {
        const filter = raw.readUInt8(rawOffset);
        rawOffset += 1;
        const line = raw.subarray(rawOffset, rawOffset + stride);
        rawOffset += stride;
        const outStart = y * stride;
        const prevStart = outStart - stride;
        for (let x = 0; x < stride; x += 1) {
            const value = line[x];
            const left = x >= channels ? pixels[outStart + x - channels] : 0;
            const up = y > 0 ? pixels[prevStart + x] : 0;
            const upLeft = y > 0 && x >= channels ? pixels[prevStart + x - channels] : 0;
            let result;
            switch (filter) {
                case 0: result = value; break;
                case 1: result = value + left; break;
                case 2: result = value + up; break;
                case 3: result = value + Math.floor((left + up) / 2); break;
                case 4: result = value + paeth(left, up, upLeft); break;
                default: throw new Error(`未知的 PNG 过滤器 ${filter}`);
            }
            pixels[outStart + x] = result & 0xff;
        }
    }

    return { width, height, channels, pixels };
}

function pixelAt(image, x, y) {
    const index = (y * image.width + x) * image.channels;
    return {
        r: image.pixels[index],
        g: image.pixels[index + 1],
        b: image.pixels[index + 2],
        a: image.channels === 4 ? image.pixels[index + 3] : 255
    };
}

/**
 * 区域代表色：取各通道中位数。
 * 中位数比平均值更抗抗锯齿边缘和残留的图标像素干扰。
 */
function regionColor(image, options = {}) {
    const inset = options.inset === undefined ? 2 : options.inset;
    const reds = [];
    const greens = [];
    const blues = [];
    for (let y = inset; y < image.height - inset; y += 1) {
        for (let x = inset; x < image.width - inset; x += 1) {
            const pixel = pixelAt(image, x, y);
            if (pixel.a === 0) continue;
            reds.push(pixel.r);
            greens.push(pixel.g);
            blues.push(pixel.b);
        }
    }
    if (!reds.length) return null;
    const median = list => {
        list.sort((a, b) => a - b);
        return list[Math.floor(list.length / 2)];
    };
    // alpha 统一用 0–1，与 parseCssColor 一致；否则与 composite() 混算出错。
    return { r: median(reds), g: median(greens), b: median(blues), a: 1 };
}

function relativeLuminance(color) {
    const channel = value => {
        const c = value / 255;
        return c <= 0.03928 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
    };
    return 0.2126 * channel(color.r) + 0.7152 * channel(color.g) + 0.0722 * channel(color.b);
}

function contrastRatio(a, b) {
    const la = relativeLuminance(a);
    const lb = relativeLuminance(b);
    const light = Math.max(la, lb);
    const dark = Math.min(la, lb);
    return (light + 0.05) / (dark + 0.05);
}

function parseCssColor(value) {
    const match = String(value || '').match(/rgba?\(([^)]+)\)/);
    if (!match) return null;
    const parts = match[1].split(',').map(item => parseFloat(item.trim()));
    if (parts.length < 3) return null;
    return { r: parts[0], g: parts[1], b: parts[2], a: parts.length > 3 ? parts[3] : 1 };
}

function composite(fg, bg) {
    const a = fg.a + bg.a * (1 - fg.a);
    if (a === 0) return { r: 0, g: 0, b: 0, a: 0 };
    return {
        r: (fg.r * fg.a + bg.r * bg.a * (1 - fg.a)) / a,
        g: (fg.g * fg.a + bg.g * bg.a * (1 - fg.a)) / a,
        b: (fg.b * fg.a + bg.b * bg.a * (1 - fg.a)) / a,
        a
    };
}

module.exports = {
    decodePng,
    pixelAt,
    regionColor,
    relativeLuminance,
    contrastRatio,
    parseCssColor,
    composite
};
