package com.zl.ai.gladosclaw.execution;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class WslPathMapperTest {
    @Test void mapsDrivePathsAndPreservesUnicodeAndSpaces() throws Exception {
        var mapped = WslPathMapper.map("D:\\项目\\Program Files\\demo", "D:\\项目", "Ubuntu-22.04");
        assertEquals("/mnt/d/项目/Program Files/demo", mapped.mapped());
    }

    @Test void rejectsOrdinaryAndOtherDistroUncPaths() {
        assertEquals("UNSUPPORTED_UNC", assertThrows(ExecutionPlanException.class,
                () -> WslPathMapper.map("\\\\server\\share", "C:\\workspace", "Ubuntu")).code());
        assertEquals("UNSUPPORTED_UNC", assertThrows(ExecutionPlanException.class,
                () -> WslPathMapper.map("\\\\wsl.localhost\\Debian\\home\\a", "C:\\workspace", "Ubuntu")).code());
    }

    @Test void rejectsMappedWorkspaceEscape() {
        var exception = assertThrows(ExecutionPlanException.class,
                () -> WslPathMapper.map("C:\\outside", "C:\\workspace", "Ubuntu"));
        assertEquals("PATH_UNRESOLVABLE", exception.code());
    }

    @Test void normalizesDotDotBeforeWorkspaceContainmentCheck() {
        var exception = assertThrows(ExecutionPlanException.class,
                () -> WslPathMapper.map("C:\\workspace\\..\\outside", "C:\\workspace", "Ubuntu"));
        assertEquals("PATH_UNRESOLVABLE", exception.code());
    }
}
