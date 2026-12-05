// 思考强度档位的中文适配（体验问题：xhigh/max/ultra 等原生档位直接露英文）。
//
// 档位取值由模型定义决定（reasoning_effort 协议下各厂商并不统一：OpenAI 系常见
// minimal/low/medium/high，部分推理模型给 xhigh/max/ultra）。这里只做**展示层**
// 翻译：已知档位补中文并保留原值便于对照配置，未知档位原样输出，绝不臆造含义。
(function () {
    const LABELS = {
        none: '关闭', off: '关闭', disabled: '关闭',
        minimal: '极简', minimum: '极简',
        low: '轻量', light: '轻量',
        medium: '标准', mid: '标准', normal: '标准', default: '默认', auto: '自动',
        high: '深度', deep: '深度',
        xhigh: '极深', 'x-high': '极深', extra_high: '极深', very_high: '极深',
        max: '最大', maximum: '最大', highest: '最大',
        ultra: '极致', extreme: '极致',
    };

    function normalize(value) {
        return String(value == null ? '' : value).trim().toLowerCase();
    }

    window.Desk.thinkingLevels = {
        /** 纯中文短标签（用于工具行"思考 深度"）。未知值原样返回。 */
        label(value) {
            const raw = String(value == null ? '' : value);
            return LABELS[normalize(raw)] || raw;
        },
        /** 「深度 high」形式：能翻译时保留英文原值，便于与模型配置对照。 */
        option(value) {
            const raw = String(value == null ? '' : value);
            const zh = LABELS[normalize(raw)];
            return zh && zh !== raw ? `${zh} ${raw}` : raw;
        },
    };
})();
