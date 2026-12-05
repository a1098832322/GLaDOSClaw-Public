package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.zl.ai.gladosclaw.web.WebUtils;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 浏览器测试夹具同步校验：{@code src/test/browser/fixtures/easter-egg-data.json} 必须与
 * {@link EasterEggHandler#buildDataNode()}（即线上 {@code /api/easter-egg/data} 的真实
 * 素材）完全一致，防止夹具复制六份同一帧或时间轴漂移。
 *
 * <p>正常测试时做等价校验；以 {@code -DupdateFixture} 运行时重新生成夹具文件。</p>
 */
@DisplayName("easter-egg 浏览器夹具与公共素材同步")
class EasterEggFixtureSyncTest {

    private static final Path FIXTURE = Paths.get("src", "test", "browser", "fixtures",
            "easter-egg-data.json");

    @Test
    @DisplayName("夹具 JSON 与公共素材一致（-DupdateFixture 时重生成）")
    void fixtureMatchesSharedSource() throws IOException {
        JsonNode expected = EasterEggHandler.buildDataNode();

        if (Boolean.getBoolean("updateFixture")) {
            Files.createDirectories(FIXTURE.getParent());
            WebUtils.MAPPER.writerWithDefaultPrettyPrinter().writeValue(FIXTURE.toFile(), expected);
            return;
        }

        assertTrue(Files.isRegularFile(FIXTURE),
                "夹具文件缺失：" + FIXTURE + "（用 -DupdateFixture 重新生成）");
        JsonNode actual = WebUtils.MAPPER.readTree(Files.readString(FIXTURE));
        assertEquals(expected, actual,
                "浏览器夹具与公共素材不一致（用 -DupdateFixture 重新生成）");
    }
}
