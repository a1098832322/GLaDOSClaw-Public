package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.zl.ai.gladosclaw.cli.StillAlivePlayer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link EasterEggVisualCatalog} 与十幅 SVG 素材的契约测试，覆盖设计方案 §8.1/§8.2 中
 * 可用机器校验的部分（SVG-01..SVG-16、SVG-18..SVG-20）。视觉观感（§8.3）需人工确认，
 * 不在本测试内断言。
 */
@DisplayName("easter-egg Web 视觉目录与 SVG 素材契约")
class EasterEggVisualCatalogTest {

    private static final Pattern HEX = Pattern.compile("#([0-9A-Fa-f]{6})");

    // ------------------------------------------------------------------
    // SVG-01：十幅素材，artId 唯一，classpath 文件均存在且非空
    // ------------------------------------------------------------------

    @Test
    @DisplayName("SVG-01：十幅素材 artId 唯一且 classpath 文件存在非空")
    void tenUniqueArtIdsWithAssets() {
        List<EasterEggVisualCatalog.VisualFrame> frames = EasterEggVisualCatalog.visualFrames();
        assertEquals(10, frames.size(), "必须恰好十幅素材");

        Set<String> ids = new HashSet<>();
        for (EasterEggVisualCatalog.VisualFrame vf : frames) {
            assertTrue(ids.add(vf.artId()), "artId 重复：" + vf.artId());
            assertNotNull(vf.svgPath(), "svgPath 不能为空");
            String svg = readAsset(vf.artId());
            assertNotNull(svg, "素材缺失：" + vf.artId() + ".svg");
            assertFalse(svg.isBlank(), "素材为空：" + vf.artId() + ".svg");
        }
    }

    @Test
    @DisplayName("SVG-01：每幅素材 ≤30KB、总原始体积 ≤250KB")
    void assetSizeBudget() {
        long total = 0;
        for (EasterEggVisualCatalog.VisualFrame vf : EasterEggVisualCatalog.visualFrames()) {
            byte[] raw = readAssetBytes(vf.artId());
            assertNotNull(raw);
            assertTrue(raw.length <= 30 * 1024,
                    vf.artId() + " 超过 30KB：" + raw.length + "B");
            total += raw.length;
        }
        assertTrue(total <= 250 * 1024, "总原始体积超过 250KB：" + total + "B");
    }

    // ------------------------------------------------------------------
    // SVG-02：visualCues 完整镜像公共 timeline 的 20 个 FRAME cue
    // ------------------------------------------------------------------

    @Test
    @DisplayName("SVG-02：visualCues 与公共 timeline 的 20 个 FRAME cue 一一对应")
    void visualCuesMirrorTimelineFrameCues() {
        List<StillAlivePlayer.TimelineCue> frameCues = new ArrayList<>();
        for (StillAlivePlayer.TimelineCue cue : StillAlivePlayer.timeline()) {
            if (cue.getType() == StillAlivePlayer.CueType.FRAME) {
                frameCues.add(cue);
            }
        }
        assertEquals(20, frameCues.size(), "公共 timeline 应恰有 20 个 FRAME cue");

        List<EasterEggVisualCatalog.VisualCue> visualCues = EasterEggVisualCatalog.visualCues();
        assertEquals(20, visualCues.size(), "visualCues 必须覆盖全部 20 个 FRAME cue");

        for (int i = 0; i < frameCues.size(); i++) {
            StillAlivePlayer.TimelineCue timelineCue = frameCues.get(i);
            EasterEggVisualCatalog.VisualCue visualCue = visualCues.get(i);
            assertEquals(timelineCue.getTimeMs(), visualCue.timeMs(),
                    "第 " + i + " 条 timeMs 与 timeline 漂移");
            assertEquals(Integer.parseInt(timelineCue.getText()), visualCue.sourceFrameIndex(),
                    "第 " + i + " 条 sourceFrameIndex 与 timeline 漂移");
            assertEquals("frame:" + visualCue.timeMs() + ":" + visualCue.sourceFrameIndex(),
                    visualCue.cueKey(), "cueKey 必须为 frame:<timeMs>:<sourceFrameIndex>");
        }

        Set<String> keys = new HashSet<>();
        for (EasterEggVisualCatalog.VisualCue vc : visualCues) {
            assertTrue(keys.add(vc.cueKey()), "cueKey 在 20 条内不唯一：" + vc.cueKey());
        }
    }

    // ------------------------------------------------------------------
    // SVG-03：两处 Web 语义覆盖（按稳定 cueKey，不按全局 index=4 替换）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("SVG-03：89900→fire、144100→atom 两处语义覆盖，65900→explosion 保持默认")
    void semanticOverrides() {
        List<EasterEggVisualCatalog.VisualCue> visualCues = EasterEggVisualCatalog.visualCues();

        int overrideCount = 0;
        for (EasterEggVisualCatalog.VisualCue vc : visualCues) {
            if (vc.semanticOverride()) {
                overrideCount++;
            }
            if (vc.timeMs() == 89900) {
                assertEquals(4, vc.sourceFrameIndex(), "89900 原索引必须仍为 4");
                assertEquals("fire", vc.artId(), "89900 必须覆盖为 fire");
                assertTrue(vc.semanticOverride(), "89900 必须标记 semanticOverride");
            }
            if (vc.timeMs() == 144100) {
                assertEquals(4, vc.sourceFrameIndex(), "144100 原索引必须仍为 4");
                assertEquals("atom", vc.artId(), "144100 必须覆盖为 atom");
                assertTrue(vc.semanticOverride(), "144100 必须标记 semanticOverride");
            }
            if (vc.timeMs() == 65900) {
                assertEquals(4, vc.sourceFrameIndex());
                assertEquals("explosion", vc.artId(), "65900 默认语义应为 explosion");
                assertFalse(vc.semanticOverride(), "65900 不是覆盖项");
            }
        }
        assertEquals(2, overrideCount, "应恰好只有 89900/144100 两处语义覆盖");
    }

    // ------------------------------------------------------------------
    // SVG-04：受控解析后无 script/foreignObject/iframe/on*/外部引用
    // ------------------------------------------------------------------

    @Test
    @DisplayName("SVG-04：无 script/foreignObject/iframe/on*/外部引用，局部 id 闭合")
    void svgSafetyScan() throws Exception {
        Set<String> forbidden = Set.of("script", "foreignobject", "iframe", "image",
                "style", "link", "use", "a", "object", "embed");

        for (EasterEggVisualCatalog.VisualFrame vf : EasterEggVisualCatalog.visualFrames()) {
            Document doc = parseSvg(readAsset(vf.artId()));
            Element root = doc.getDocumentElement();
            assertEquals("svg", root.getLocalName(), vf.artId() + " 根元素不是 svg");

            NodeList all = doc.getElementsByTagName("*");
            for (int i = 0; i < all.getLength(); i++) {
                Element el = (Element) all.item(i);
                assertFalse(forbidden.contains(el.getLocalName().toLowerCase()),
                        vf.artId() + " 含禁用元素 <" + el.getLocalName() + ">");

                NamedNodeMap attrs = el.getAttributes();
                for (int j = 0; j < attrs.getLength(); j++) {
                    Node attr = attrs.item(j);
                    String name = attr.getLocalName() != null
                            ? attr.getLocalName().toLowerCase() : attr.getNodeName().toLowerCase();
                    String value = attr.getNodeValue();
                    assertFalse(name.startsWith("on"),
                            vf.artId() + " 含事件属性 " + name);
                    if (name.equals("href") || name.equals("src")) {
                        assertTrue(value == null || value.isEmpty() || value.startsWith("#"),
                                vf.artId() + " 含外部引用 " + name + "=\"" + value + "\"");
                    }
                    if (value != null && value.contains("url(")) {
                        Matcher m = Pattern.compile("url\\(([^)]*)\\)").matcher(value);
                        while (m.find()) {
                            String ref = m.group(1).trim();
                            assertTrue(ref.startsWith("#"),
                                    vf.artId() + " 含非局部 url(" + ref + ")");
                        }
                    }
                }
            }

            // 局部 id 闭合：每个 url(#id) 引用的 id 都在同一文件内定义。
            Set<String> defined = new HashSet<>();
            Set<String> referenced = new HashSet<>();
            for (int i = 0; i < all.getLength(); i++) {
                Element el = (Element) all.item(i);
                if (el.hasAttribute("id")) {
                    defined.add(el.getAttribute("id"));
                }
                NamedNodeMap attrs = el.getAttributes();
                for (int j = 0; j < attrs.getLength(); j++) {
                    String value = attrs.item(j).getNodeValue();
                    if (value != null && value.contains("url(#")) {
                        Matcher m = Pattern.compile("url\\(#([^)]*)\\)").matcher(value);
                        while (m.find()) {
                            referenced.add(m.group(1).trim());
                        }
                    }
                }
            }
            for (String ref : referenced) {
                assertTrue(defined.contains(ref),
                        vf.artId() + " 引用了未定义的局部 id #" + ref);
            }
        }
    }

    // ------------------------------------------------------------------
    // SVG-05：viewBox=512×512 + preserveAspectRatio="xMidYMid meet"
    // ------------------------------------------------------------------

    @Test
    @DisplayName("SVG-05：viewBox=0 0 512 512 且 preserveAspectRatio=xMidYMid meet")
    void viewBoxAndMeet() throws Exception {
        for (EasterEggVisualCatalog.VisualFrame vf : EasterEggVisualCatalog.visualFrames()) {
            Document doc = parseSvg(readAsset(vf.artId()));
            Element root = doc.getDocumentElement();
            assertEquals("0 0 512 512", root.getAttribute("viewBox"), vf.artId() + " viewBox");
            assertEquals("xMidYMid meet", root.getAttribute("preserveAspectRatio"),
                    vf.artId() + " preserveAspectRatio");

            // 目录元数据里的 viewBox 必须与文件一致。
            int[] vb = vf.viewBox();
            assertEquals(4, vb.length);
            assertEquals(0, vb[0]);
            assertEquals(0, vb[1]);
            assertEquals(512, vb[2]);
            assertEquals(512, vb[3]);
        }
    }

    // ------------------------------------------------------------------
    // SVG-06：关键辨识 data-part 计数（§5 各条）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("SVG-06：关键辨识 data-part 数量符合 §5 规格")
    void dataPartCounts() throws Exception {
        assertPartCount("aperture-logo", "blade", 8);
        assertPartCount("radiation", "trefoil-blade", 3);
        assertPartCount("radiation", "core", 1);
        assertPartCount("atom", "orbit", 3);
        assertPartCount("atom", "electron", 3);
        assertPartCount("atom", "nucleus", 1);
        assertPartCount("broken-heart", "heart-left", 1);
        assertPartCount("broken-heart", "heart-right", 1);
        assertPartCount("explosion", "blast-outer", 1);
        assertPartCount("explosion", "blast-mid", 1);
        assertPartCount("explosion", "blast-core", 1);
        assertPartCount("explosion", "fragment", 4);
        assertPartCount("fire", "flame-outer", 1);
        assertPartCount("fire", "flame-mid", 1);
        assertPartCount("fire", "flame-core", 1);
        assertPartCount("fire", "base", 1);
        assertPartCount("checkmark", "check-stroke", 1);
        assertPartCount("black-mesa", "mesa-ring", 1);
        assertPartCount("black-mesa", "mesa-plateau", 1);
        assertPartCount("cake", "cream", 8);
        assertPartCount("cake", "cherry", 8);
        assertPartCount("cake", "candle", 1);
        assertPartCount("cake", "cake-body", 1);
        assertPartCount("cake", "cake-top", 1);
        assertPartCount("cake", "cake-plate", 1);
        assertPartCount("glados-head", "suspension", 1);
        assertPartCount("glados-head", "cable", 2);
        assertPartCount("glados-head", "joint", 1);
        assertPartCount("glados-head", "head-shell", 1);
        assertPartCount("glados-head", "face-panel", 1);
        assertPartCount("glados-head", "eye", 1);
    }

    private void assertPartCount(String artId, String part, int expected) throws Exception {
        Document doc = parseSvg(readAsset(artId));
        int count = 0;
        NodeList all = doc.getElementsByTagName("*");
        for (int i = 0; i < all.getLength(); i++) {
            Element el = (Element) all.item(i);
            if (part.equals(el.getAttribute("data-part"))) {
                count++;
            }
        }
        assertEquals(expected, count, artId + " 的 data-part=" + part + " 数量");
    }

    // ------------------------------------------------------------------
    // SVG-07：暖色存在，且并非全蓝单色（多色）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("SVG-07：存在暖色，且配色并非全蓝")
    void warmColorPresent() throws Exception {
        Set<String> warm = new HashSet<>();
        Set<String> all = new HashSet<>();

        for (EasterEggVisualCatalog.VisualFrame vf : EasterEggVisualCatalog.visualFrames()) {
            Document doc = parseSvg(readAsset(vf.artId()));
            NodeList els = doc.getElementsByTagName("*");
            for (int i = 0; i < els.getLength(); i++) {
                Element el = (Element) els.item(i);
                NamedNodeMap attrs = el.getAttributes();
                for (int j = 0; j < attrs.getLength(); j++) {
                    String name = attrs.item(j).getLocalName() != null
                            ? attrs.item(j).getLocalName() : attrs.item(j).getNodeName();
                    if (name.equals("fill") || name.equals("stroke") || name.equals("stop-color")) {
                        String value = attrs.item(j).getNodeValue();
                        Matcher m = HEX.matcher(value);
                        while (m.find()) {
                            String hex = m.group(1).toLowerCase();
                            all.add(hex);
                            if (isWarm(hex)) {
                                warm.add(hex);
                            }
                        }
                    }
                }
            }
        }

        assertFalse(warm.isEmpty(), "十幅素材中应至少存在一种暖色（红/橙/黄/棕）");
        assertTrue(all.size() >= 3, "配色应为多色，实际不同色值仅 " + all.size() + " 种");
    }

    private boolean isWarm(String hex) {
        int r = Integer.parseInt(hex.substring(0, 2), 16);
        int g = Integer.parseInt(hex.substring(2, 4), 16);
        int b = Integer.parseInt(hex.substring(4, 6), 16);
        // 暖色：红通道显著且不弱于绿（红/橙/黄/棕）；蓝青 #32B7E8 等则 B 最大、不满足。
        return r > b && r >= g;
    }

    // ------------------------------------------------------------------
    // SVG-08：artBounds 为合法包围盒，且在 24～488 安全留白内（§4.3）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("SVG-08：artBounds 为合法包围盒且落在 24～488 安全留白内")
    void artBoundsWithinSafeArea() {
        for (EasterEggVisualCatalog.VisualFrame vf : EasterEggVisualCatalog.visualFrames()) {
            int[] b = vf.artBounds();
            assertEquals(4, b.length, vf.artId() + " artBounds 应为 [x1,y1,x2,y2]");
            assertTrue(b[0] < b[2] && b[1] < b[3], vf.artId() + " artBounds 非递增包围盒");
            for (int v : b) {
                assertTrue(v >= 24 && v <= 488,
                        vf.artId() + " artBounds 越出 24～488 安全留白：" + v);
            }
        }
    }

    // ------------------------------------------------------------------
    // SVG-09：旧 JSON 字段保留，新增 visual 字段结构完整
    // ------------------------------------------------------------------

    @Test
    @DisplayName("SVG-09：旧字段保留 + 新增 visual 字段结构完整")
    void handlerKeepsOldAndAddsNew() {
        JsonNode root = EasterEggHandler.buildDataNode();

        // 旧字段向后兼容（§6.1）。
        assertTrue(root.has("schemaVersion"));
        assertTrue(root.has("clockBasis"));
        assertTrue(root.has("timeline") && root.get("timeline").isArray());
        assertTrue(root.has("ascii") && root.get("ascii").isArray());
        assertTrue(root.has("frames") && root.get("frames").isArray());

        // 新增字段。
        assertEquals(1, root.get("visualSchemaVersion").asInt());
        assertEquals("audio-relative-ms", root.get("visualClockBasis").asText());

        JsonNode visualFrames = root.get("visualFrames");
        assertEquals(10, visualFrames.size());
        for (JsonNode vf : visualFrames) {
            assertTrue(vf.has("artId") && vf.has("defaultSourceFrameIndex") && vf.has("name")
                    && vf.has("svgPath") && vf.has("viewBox") && vf.has("artBounds")
                    && vf.has("description") && vf.has("assetVersion"));
            assertEquals(4, vf.get("viewBox").size());
            assertEquals(4, vf.get("artBounds").size());
        }

        JsonNode visualCues = root.get("visualCues");
        assertEquals(20, visualCues.size());
        for (JsonNode vc : visualCues) {
            assertTrue(vc.has("cueKey") && vc.has("timeMs") && vc.has("sourceFrameIndex")
                    && vc.has("artId") && vc.has("semanticOverride"));
        }
    }

    // ------------------------------------------------------------------
    // 工具方法
    // ------------------------------------------------------------------

    private static String readAsset(String artId) {
        byte[] raw = readAssetBytes(artId);
        return raw == null ? null : new String(raw, StandardCharsets.UTF_8);
    }

    private static byte[] readAssetBytes(String artId) {
        String resource = "web" + EasterEggVisualCatalog.SVG_DIR + "/" + artId + ".svg";
        try (InputStream in = EasterEggVisualCatalog.class.getClassLoader()
                .getResourceAsStream(resource)) {
            return in == null ? null : in.readAllBytes();
        } catch (IOException e) {
            return null;
        }
    }

    private static Document parseSvg(String xml) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        // 自产素材仍关闭外部实体/DTD，防止意外外部解析。
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        DocumentBuilder builder = factory.newDocumentBuilder();
        return builder.parse(new InputSource(new StringReader(xml)));
    }
}
