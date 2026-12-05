package com.zl.ai.gladosclaw.tools;

import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ExecOutputEncodingTest {
    @Test void decodesBomMarkedUtf16AndPreservesUtf8() {
        assertEquals("中文 output", ExecTool.decodeWithDetection("\ufeff中文 output".getBytes(StandardCharsets.UTF_16LE)));
        assertEquals("中文 output", ExecTool.decodeWithDetection("\ufeff中文 output".getBytes(StandardCharsets.UTF_16BE)));
        assertEquals("中文 output", ExecTool.decodeWithDetection("中文 output".getBytes(StandardCharsets.UTF_8)));
    }
}
