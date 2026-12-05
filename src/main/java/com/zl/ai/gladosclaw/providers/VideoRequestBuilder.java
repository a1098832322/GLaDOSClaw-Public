package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.config.ModelsConfig;

import java.io.IOException;
import java.util.Set;

/**
 * 视频生成请求构建器（需求 VGI-02 / VGI-09~13）：按模型前缀把 6 类视频模型统一
 * 分发到各自的 input/media/parameters 映射，集中做素材组合校验（D5）与语义媒体
 * 类型映射（D6）。
 *
 * <p>阿里云百炼 6 类视频模型共用同一套异步合成端点与 {@code {model, input, parameters}}
 * 请求体骨架（调研 §2.1），差异集中在：</p>
 * <ul>
 *   <li>素材组合约束（wan3 首尾帧与 reference 互斥；MiniMax 图生与多模态互斥）；</li>
 *   <li>媒体 wire 命名（wan3 的 {@code reference_video} vs MiniMax 的 {@code feature}）；</li>
 *   <li>参数默认值与必填项（watermark 默认值、MiniMax 的 resolution/duration 必填等）。</li>
 * </ul>
 *
 * <p>本类只构建提交 JSON 体，不发送请求；「创建任务 → 轮询 → 下载」由声明式异步
 * 引擎（imagetask 包）与 {@code VideoTaskEngine} 完成。</p>
 */
public final class VideoRequestBuilder {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private VideoRequestBuilder() {}

    /** 内部模型族分类（需求 D1：按模型名前缀分发）。 */
    public enum VideoModelKind {
        WAN3, HAPPYHORSE_T2V, HAPPYHORSE_I2V, HAPPYHORSE_R2V, HAPPYHORSE_VIDEO_EDIT, MINIMAX
    }

    /**
     * 构建视频合成提交 JSON 体（{@code model + input.prompt + input.media + parameters}）。
     *
     * <p>在序列化前完成素材组合校验与参数校验，提前拦截无效请求，避免浪费上游
     * 调用（视频单次成本高，拦截收益大，需求 D5）。</p>
     *
     * @throws IOException 组合/参数不合法（携带可读中文错误，调用方按请求失败处理，不换模型重试）
     */
    public static ObjectNode buildSubmitBody(VideoGenerationRequest request,
                                             ModelsConfig.ModelDefinition definition) throws IOException {
        String model = definition.getModel();
        VideoModelKind kind = definition.getMediaAdapter() != null && definition.getMediaAdapter().selected().getVideoModelKind() != null
                ? VideoModelKind.valueOf(definition.getMediaAdapter().selected().getVideoModelKind()) : classify(model);
        validate(request, kind, model);

        ObjectNode body = MAPPER.createObjectNode();
        body.put("model", model);

        ObjectNode input = body.putObject("input");
        input.put("prompt", request.getPrompt());

        ArrayNode media = buildMedia(request, kind);
        if (media != null && !media.isEmpty()) {
            input.set("media", media);
        }

        ObjectNode parameters = buildParameters(request, kind);
        if (parameters != null && !parameters.isEmpty()) {
            body.set("parameters", parameters);
        }
        return body;
    }

    // ==================== 模型分类 ====================

    public static VideoModelKind classify(String model) throws IOException {
        if (model == null || model.isBlank()) {
            throw new IOException("视频模型名为空，无法构建请求");
        }
        String m = model.trim();
        if (m.startsWith("wan3.0-video")) return VideoModelKind.WAN3;
        if (m.startsWith("MiniMax")) return VideoModelKind.MINIMAX;
        if (m.contains("video-edit")) return VideoModelKind.HAPPYHORSE_VIDEO_EDIT;
        if (m.endsWith("-t2v")) return VideoModelKind.HAPPYHORSE_T2V;
        if (m.endsWith("-i2v")) return VideoModelKind.HAPPYHORSE_I2V;
        if (m.endsWith("-r2v")) return VideoModelKind.HAPPYHORSE_R2V;
        throw new IOException("无法识别的视频模型（首期仅支持 wan3.0-video / happyhorse / MiniMax）：" + m);
    }

    /** 各模型族默认帧率（需求 §2.3：wan3=30，happyhorse i2v=24，其余按文档约定）。 */
    public static Integer defaultFps(VideoModelKind kind) {
        return switch (kind) {
            case WAN3 -> 30;
            case HAPPYHORSE_T2V, HAPPYHORSE_R2V, HAPPYHORSE_VIDEO_EDIT, MINIMAX -> 24;
            case HAPPYHORSE_I2V -> 24;
        };
    }

    // ==================== 校验（D5 素材组合 + 参数） ====================

    private static void validate(VideoGenerationRequest request, VideoModelKind kind, String model)
            throws IOException {
        if (request.getPrompt() == null || request.getPrompt().isBlank()) {
            throw new IOException("视频描述（prompt）不能为空");
        }
        int promptMax = kind == VideoModelKind.MINIMAX ? 7000
                : kind == VideoModelKind.HAPPYHORSE_T2V ? 2500 : 20000;
        if (request.getPrompt().length() > promptMax) {
            throw new IOException("模型 " + model + " 提示词长度上限 " + promptMax
                    + " 字符，当前 " + request.getPrompt().length());
        }
        validateCombination(request, kind, model);
        validateParameters(request, kind, model);
    }

    /** 素材组合校验（需求 D5）：提前拦截无效组合。 */
    private static void validateCombination(VideoGenerationRequest request, VideoModelKind kind, String model)
            throws IOException {
        boolean hasFrame = request.hasFrame();
        boolean hasReference = request.hasMedia(VideoGenerationRequest.MediaKind.REFERENCE_IMAGE)
                || request.hasMedia(VideoGenerationRequest.MediaKind.REFERENCE_VIDEO)
                || request.hasMedia(VideoGenerationRequest.MediaKind.REFERENCE_AUDIO);
        boolean hasFile = request.hasMedia(VideoGenerationRequest.MediaKind.FILE);
        boolean hasLink = request.hasMedia(VideoGenerationRequest.MediaKind.LINK);
        boolean hasVideo = request.hasMedia(VideoGenerationRequest.MediaKind.VIDEO);

        switch (kind) {
            case WAN3 -> {
                if (hasFrame && (hasReference || hasFile || hasLink)) {
                    throw new IOException("万相 3.0 首帧/尾帧与参考图/参考视频/参考音频/文件/链接互斥，不可混用");
                }
                if (hasFile && hasLink) {
                    throw new IOException("万相 3.0 文件与网页链接二选一，不可同时输入");
                }
                if (request.mediaCount(VideoGenerationRequest.MediaKind.REFERENCE_IMAGE) > 10) {
                    throw new IOException("万相 3.0 参考图最多 10 张");
                }
                if (request.mediaCount(VideoGenerationRequest.MediaKind.REFERENCE_VIDEO) > 5) {
                    throw new IOException("万相 3.0 参考视频最多 5 段");
                }
                if (request.mediaCount(VideoGenerationRequest.MediaKind.REFERENCE_AUDIO) > 5) {
                    throw new IOException("万相 3.0 参考音频最多 5 段");
                }
            }
            case MINIMAX -> {
                if (hasFrame && hasReference) {
                    throw new IOException("MiniMax 图生视频（首帧/尾帧）与多模态参考生视频（参考图/参考视频/参考音频）互斥");
                }
                if (request.mediaCount(VideoGenerationRequest.MediaKind.REFERENCE_IMAGE) > 9) {
                    throw new IOException("MiniMax 参考图最多 9 张");
                }
                if (request.mediaCount(VideoGenerationRequest.MediaKind.REFERENCE_VIDEO) > 3) {
                    throw new IOException("MiniMax 参考视频最多 3 段");
                }
                if (request.mediaCount(VideoGenerationRequest.MediaKind.REFERENCE_AUDIO) > 3) {
                    throw new IOException("MiniMax 参考音频最多 3 段");
                }
            }
            case HAPPYHORSE_T2V -> {
                if (hasFrame || hasReference || hasVideo) {
                    throw new IOException("HappyHorse 文生视频不接受媒体素材，请使用对应图生/参考生模型");
                }
            }
            case HAPPYHORSE_I2V -> {
                if (request.mediaCount(VideoGenerationRequest.MediaKind.FIRST_FRAME) != 1) {
                    throw new IOException("HappyHorse 图生视频需要恰好 1 张首帧（first_frame）");
                }
                if (request.mediaCount(VideoGenerationRequest.MediaKind.LAST_FRAME) > 0
                        || hasReference || hasVideo) {
                    throw new IOException("HappyHorse 图生视频只支持单张首帧，不接受其他素材");
                }
            }
            case HAPPYHORSE_R2V -> {
                int refCount = request.mediaCount(VideoGenerationRequest.MediaKind.REFERENCE_IMAGE);
                if (refCount < 1 || refCount > 9) {
                    throw new IOException("HappyHorse 参考生视频需要 1~9 张参考图（reference_image），当前 " + refCount);
                }
                if (request.hasMedia(VideoGenerationRequest.MediaKind.REFERENCE_VIDEO)
                        || request.hasMedia(VideoGenerationRequest.MediaKind.REFERENCE_AUDIO)) {
                    throw new IOException("HappyHorse 参考生视频仅支持参考图，不接受参考视频/参考音频");
                }
            }
            case HAPPYHORSE_VIDEO_EDIT -> {
                if (request.mediaCount(VideoGenerationRequest.MediaKind.VIDEO) != 1) {
                    throw new IOException("HappyHorse 视频编辑需要恰好 1 段待编辑源视频（video）");
                }
                if (request.mediaCount(VideoGenerationRequest.MediaKind.REFERENCE_IMAGE) > 5) {
                    throw new IOException("HappyHorse 视频编辑参考图最多 5 张");
                }
            }
        }
    }

    /** 参数校验（需求 VGI-13）：分辨率/比例/时长/watermark 按模型区分。 */
    private static void validateParameters(VideoGenerationRequest request, VideoModelKind kind, String model)
            throws IOException {
        Integer duration = request.getDuration();
        if (duration != null) {
            int min = switch (kind) {
                case WAN3 -> 2;
                case MINIMAX -> 4;
                default -> 3;
            };
            int max = kind == VideoModelKind.MINIMAX ? 15 : kind == VideoModelKind.WAN3 ? 30 : 15;
            // wan3 支持 -1 智能时长
            boolean smartAllowed = kind == VideoModelKind.WAN3 && duration == -1;
            if (!smartAllowed && (duration < min || duration > max)) {
                throw new IOException("模型 " + model + " 时长须在 " + min + "~" + max + " 秒之间，当前 " + duration);
            }
        }
        if (kind == VideoModelKind.MINIMAX && duration == null) {
            throw new IOException("MiniMax 的时长（duration）必填，按秒计费，须在 4~15 秒之间");
        }
        if (kind == VideoModelKind.MINIMAX && request.getResolution() == null) {
            throw new IOException("MiniMax 的分辨率（resolution）必填，仅支持 768P / 2K");
        }
        if (kind == VideoModelKind.MINIMAX && request.getRatio() != null
                && "adaptive".equalsIgnoreCase(request.getRatio())) {
            throw new IOException("MiniMax 文生视频的 ratio 不能为 adaptive，请指定具体宽高比");
        }
    }

    // ==================== 媒体映射（D6） ====================

    /**
     * 语义媒体类型 → 各模型 wire 值映射（需求 D6）。
     * 不支持的语义类型返回 null（上层已做组合校验，此处兜底静默忽略）。
     */
    private static String wireType(VideoModelKind kind, VideoGenerationRequest.MediaKind semantic) {
        return switch (kind) {
            case WAN3 -> switch (semantic) {
                case FIRST_FRAME -> "first_frame";
                case LAST_FRAME -> "last_frame";
                case REFERENCE_IMAGE -> "reference_image";
                case REFERENCE_VIDEO -> "reference_video";
                case REFERENCE_AUDIO -> "reference_audio";
                case FILE -> "file";
                case LINK -> "link";
                case VIDEO -> "reference_video";
            };
            case MINIMAX -> switch (semantic) {
                case FIRST_FRAME -> "first_frame";
                case LAST_FRAME -> "last_frame";
                case REFERENCE_IMAGE -> "image_url";
                case REFERENCE_VIDEO -> "feature";
                case REFERENCE_AUDIO -> "driving_audio";
                default -> null;
            };
            case HAPPYHORSE_T2V -> null;
            case HAPPYHORSE_I2V -> semantic == VideoGenerationRequest.MediaKind.FIRST_FRAME
                    ? "first_frame" : null;
            case HAPPYHORSE_R2V -> semantic == VideoGenerationRequest.MediaKind.REFERENCE_IMAGE
                    ? "reference_image" : null;
            case HAPPYHORSE_VIDEO_EDIT -> switch (semantic) {
                case VIDEO -> "video";
                case REFERENCE_IMAGE -> "reference_image";
                default -> null;
            };
        };
    }

    private static ArrayNode buildMedia(VideoGenerationRequest request, VideoModelKind kind) {
        ArrayNode media = null;
        for (VideoGenerationRequest.VideoMedia item : request.mediaList()) {
            String wire = wireType(kind, item.getKind());
            if (wire == null) continue;
            String url = mediaUrl(item);
            if (url == null || url.isBlank()) continue;
            if (media == null) media = MAPPER.createArrayNode();
            ObjectNode entry = media.addObject();
            entry.put("type", wire);
            entry.put("url", url);
        }
        return media;
    }

    /** 二进制的图片/视频/音频优先 data URL，其次 URL；文件/链接取 text 或 url。 */
    private static String mediaUrl(VideoGenerationRequest.VideoMedia item) {
        if (item.hasBase64()) return item.toDataUrl();
        if (item.hasUrl()) return item.getUrl();
        if (item.hasText()) return item.getText();
        return null;
    }

    // ==================== 参数构建 ====================

    private static ObjectNode buildParameters(VideoGenerationRequest request, VideoModelKind kind) {
        ObjectNode p = MAPPER.createObjectNode();
        String resolution = request.getResolution();
        String ratio = request.getRatio();
        Integer duration = request.getDuration();

        switch (kind) {
            case WAN3 -> {
                if (resolution != null && !resolution.isBlank()) p.put("resolution", resolution);
                if (ratio != null && !ratio.isBlank()) p.put("ratio", ratio);
                if (duration != null) p.put("duration", duration);
                if (request.getAudio() != null) p.put("audio", request.getAudio());
                if (request.getSeed() != null) p.put("seed", request.getSeed());
                if (request.getPromptExtend() != null) p.put("prompt_extend", request.getPromptExtend());
                if (request.getWatermark() != null) p.put("watermark", request.getWatermark());
            }
            case HAPPYHORSE_T2V -> {
                if (resolution != null && !resolution.isBlank()) p.put("resolution", resolution);
                if (ratio != null && !ratio.isBlank()) p.put("ratio", ratio);
                if (duration != null) p.put("duration", duration);
                if (request.getWatermark() != null) p.put("watermark", request.getWatermark());
                if (request.getSeed() != null) p.put("seed", request.getSeed());
            }
            case HAPPYHORSE_I2V -> {
                if (resolution != null && !resolution.isBlank()) p.put("resolution", resolution);
                // i2v 不支持 ratio，宽高比跟随首帧
                if (duration != null) p.put("duration", duration);
                if (request.getWatermark() != null) p.put("watermark", request.getWatermark());
                if (request.getSeed() != null) p.put("seed", request.getSeed());
            }
            case HAPPYHORSE_R2V -> {
                if (resolution != null && !resolution.isBlank()) p.put("resolution", resolution);
                if (ratio != null && !ratio.isBlank()) p.put("ratio", ratio);
                if (duration != null) p.put("duration", duration);
                if (request.getWatermark() != null) p.put("watermark", request.getWatermark());
                if (request.getSeed() != null) p.put("seed", request.getSeed());
            }
            case HAPPYHORSE_VIDEO_EDIT -> {
                if (resolution != null && !resolution.isBlank()) p.put("resolution", resolution);
                if (request.getWatermark() != null) p.put("watermark", request.getWatermark());
                if (request.getSeed() != null) p.put("seed", request.getSeed());
            }
            case MINIMAX -> {
                if (resolution != null && !resolution.isBlank()) p.put("resolution", resolution);
                if (ratio != null && !ratio.isBlank()) p.put("ratio", ratio);
                if (duration != null) p.put("duration", duration);
                if (request.getWatermark() != null) p.put("watermark", request.getWatermark());
                if (request.getSeed() != null) p.put("seed", request.getSeed());
            }
        }
        return p;
    }

    // ==================== 静态工具 ====================

    /** 各模型族支持的 resolution 取值集合（用于文档/校验，实际放行交给上游）。 */
    static Set<String> supportedResolutions(VideoModelKind kind) {
        return switch (kind) {
            case MINIMAX -> Set.of("768P", "2K");
            case HAPPYHORSE_VIDEO_EDIT -> Set.of("1080P", "720P");
            default -> Set.of("1080P", "720P", "480P");
        };
    }

    /** 判断模型字符串是否为视频模型（wan3 / happyhorse / minimax 前缀，供服务层与工具层使用）。 */
    public static boolean isVideoModel(String model) {
        if (model == null) return false;
        String m = model.trim();
        return m.startsWith("wan3.0-video") || m.startsWith("MiniMax") || m.startsWith("happyhorse-");
    }
}
