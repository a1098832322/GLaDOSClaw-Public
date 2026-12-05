package com.zl.ai.gladosclaw.agent.context;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.util.StringUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;

/**
 * 引导文件部分。
 * 从工作空间加载 AGENTS.md、SOUL.md、USER.md、IDENTITY.md 等自定义配置文件。
 */
public class BootstrapSection implements ContextSection {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("context");

    private static final List<String> BOOTSTRAP_FILES = List.of(
            "AGENTS.md", "SOUL.md", "USER.md", "PROFILE.md"
    );

    @Override
    public String name() {
        return "Bootstrap";
    }

    @Override
    public String build(SectionContext context) {
        StringBuilder result = new StringBuilder();

        for (String filename : BOOTSTRAP_FILES) {
            String content = loadBootstrapFile(context.effectiveWorkspace(), filename);
            if (StringUtils.isNotBlank(content)) {
                result.append("## ").append(filename).append("\n\n");
                result.append(content).append("\n\n");
            }
        }

        return result.toString();
    }

    /**
     * 加载单个引导文件。
     */
    private String loadBootstrapFile(String workspace, String filename) {
        try {
            String filePath = Paths.get(workspace, filename).toString();
            if (Files.exists(Paths.get(filePath))) {
                return Files.readString(Paths.get(filePath));
            }
        } catch (IOException e) {
            logger.debug("Failed to load bootstrap file", Map.of(
                    "filename", filename,
                    "error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
        }
        return "";
    }
}
