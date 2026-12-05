package com.zl.ai.gladosclaw.web.handler;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Web 彩蛋的视觉素材目录与 20 条 FRAME 语义映射（与 {@code StillAlivePlayer} 的 CLI ASCII
 * 数据分离，只服务 Web 表现层）。
 *
 * <p>职责：</p>
 * <ul>
 *   <li>十幅固定 SVG 素材（{@code web/assets/easter-egg/*.svg}）的语义 ID、题名、
 *       viewBox、实际墨迹范围（artBounds）、描述与内容校验摘要（assetVersion）；</li>
 *   <li>完整覆盖公共 timeline 中 20 个 FRAME cue 的 {@code visualCues} 映射，其中
 *       89900 与 144100 两处是 Web 语义覆盖（原 CLI 索引 4 在片尾语境下分别对应
 *       「火焰」「原子」，而不是「爆炸」）。</li>
 * </ul>
 *
 * <p>本类只描述「表现」，绝不改公共歌词/音频/CLI ASCII 时间轴。所有时间戳与源帧索引
 * 均来自 {@code StillAlivePlayer.timeline()} 的 FRAME cue（见
 * {@code EasterEggVisualCatalogTest#visualCuesMirrorTimelineFrameCues()} 的锁定校验）。</p>
 */
public final class EasterEggVisualCatalog {

    /** Web 视觉目录的 schema 版本（独立于 {@code StillAlivePlayer.schemaVersion()}）。 */
    public static final int VISUAL_SCHEMA_VERSION = 1;
    public static final String CLOCK_BASIS = "audio-relative-ms";
    /** 浏览器侧的静态资源 URL 前缀，与 classpath 资源 {@code web/assets/easter-egg/} 对应。 */
    public static final String SVG_DIR = "/assets/easter-egg";

    /** 统一 viewBox（§4.1）。 */
    private static final int[] VIEW_BOX = { 0, 0, 512, 512 };

    private EasterEggVisualCatalog() {
    }

    /** 单幅 SVG 素材的元数据。 */
    public record VisualFrame(
            String artId,
            int defaultSourceFrameIndex,
            String name,
            String svgPath,
            int[] viewBox,
            int[] artBounds,
            String description,
            String assetVersion) {
    }

    /** 一条 FRAME cue 的 Web 语义映射。 */
    public record VisualCue(
            String cueKey,
            int timeMs,
            int sourceFrameIndex,
            String artId,
            boolean semanticOverride) {
    }

    private static final String[] ART_IDS = {
            "aperture-logo", "radiation", "atom", "broken-heart", "explosion",
            "fire", "checkmark", "black-mesa", "cake", "glados-head"
    };

    private static final String[] NAMES = {
            "Aperture 光圈标志", "辐射三叶警示", "原子", "破碎爱心", "爆炸",
            "火焰", "对勾", "Black Mesa 徽记", "Portal 蛋糕", "GLaDOS 机械头部"
    };

    private static final String[] DESCRIPTIONS = {
            "八片快门叶片、中央空孔的 Aperture Science 标志",
            "中央圆与三瓣宽扇形的辐射警示符号",
            "三条椭圆轨道与原子核的科学符号",
            "双瓣红心与中央锯齿断裂",
            "放射状尖角冲击轮廓",
            "三层橙金火苗与燃烧底座",
            "实验成功的对勾",
            "圆环与下半平顶台地的实验室徽记",
            "巧克力圆蛋糕、奶油、樱桃与单根蜡烛",
            "白色机械面壳、黑面板与单只黄色机械眼"
    };

    /** 实际墨迹范围（§5 各条给出的 viewBox 设计值；黑色外发光不超安全留白）。 */
    private static final int[][] ART_BOUNDS = {
            { 68, 68, 444, 444 },   // aperture-logo
            { 84, 84, 428, 428 },   // radiation
            { 78, 95, 434, 417 },   // atom
            { 112, 116, 412, 414 }, // broken-heart
            { 72, 72, 448, 438 },   // explosion
            { 112, 78, 408, 435 },  // fire
            { 108, 124, 415, 378 }, // checkmark
            { 65, 65, 447, 447 },   // black-mesa
            { 79, 117, 433, 433 },  // cake
            { 126, 68, 404, 434 }   // glados-head
    };

    private static final Map<String, String> ASSET_VERSIONS = computeAssetVersions();

    private static Map<String, String> computeAssetVersions() {
        Map<String, String> versions = new HashMap<>();
        for (String artId : ART_IDS) {
            versions.put(artId, assetVersionOf(artId));
        }
        return versions;
    }

    /** 内容校验摘要：SHA-256 前 8 位十六进制；文件缺失/读取失败时为 {@code ""}。 */
    private static String assetVersionOf(String artId) {
        String resource = "web" + SVG_DIR + "/" + artId + ".svg";
        try (InputStream in = EasterEggVisualCatalog.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                return "";
            }
            return sha256Hex8(in.readAllBytes());
        } catch (IOException e) {
            return "";
        }
    }

    private static String sha256Hex8(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder sb = new StringBuilder(8);
            for (int i = 0; i < 4; i++) {
                sb.append(String.format("%02x", digest[i]));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            return "";
        }
    }

    public static int visualSchemaVersion() {
        return VISUAL_SCHEMA_VERSION;
    }

    public static List<VisualFrame> visualFrames() {
        List<VisualFrame> frames = new java.util.ArrayList<>(ART_IDS.length);
        for (int i = 0; i < ART_IDS.length; i++) {
            String artId = ART_IDS[i];
            frames.add(new VisualFrame(
                    artId,
                    i, // defaultSourceFrameIndex 与 CLI ASCII 索引一致（§2.2 表）
                    NAMES[i],
                    SVG_DIR + "/" + artId + ".svg",
                    VIEW_BOX.clone(),
                    ART_BOUNDS[i].clone(),
                    DESCRIPTIONS[i],
                    ASSET_VERSIONS.get(artId)));
        }
        return frames;
    }

    /**
     * 20 条 FRAME cue 的 Web 语义映射，顺序与公共 timeline 一致。
     *
     * <p>{@code cueKey = "frame:<timeMs>:<sourceFrameIndex>"}（在 20 条 FRAME cue 中唯一）。
     * 89900（源索引 4）语义覆盖为 {@code fire}、144100（源索引 4）覆盖为 {@code atom}，
     * 其余按默认源索引对应素材。</p>
     */
    public static List<VisualCue> visualCues() {
        return List.of(
                cue(16400, 0, "aperture-logo", false),
                cue(27900, 1, "radiation", false),
                cue(30070, 0, "aperture-logo", false),
                cue(37900, 2, "atom", false),
                cue(41930, 0, "aperture-logo", false),
                cue(63100, 3, "broken-heart", false),
                cue(65900, 4, "explosion", false),
                cue(73700, 5, "fire", false),
                cue(79800, 6, "checkmark", false),
                cue(89900, 4, "fire", true),
                cue(92030, 2, "atom", false),
                cue(94100, 0, "aperture-logo", false),
                cue(120770, 7, "black-mesa", false),
                cue(129600, 8, "cake", false),
                cue(134130, 9, "glados-head", false),
                cue(136100, 1, "radiation", false),
                cue(138170, 0, "aperture-logo", false),
                cue(142030, 2, "atom", false),
                cue(144100, 4, "atom", true),
                cue(146100, 0, "aperture-logo", false));
    }

    private static VisualCue cue(int timeMs, int sourceFrameIndex, String artId, boolean override) {
        return new VisualCue("frame:" + timeMs + ":" + sourceFrameIndex,
                timeMs, sourceFrameIndex, artId, override);
    }
}
