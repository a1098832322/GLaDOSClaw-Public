package com.zl.ai.gladosclaw.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * 按路径写锁的符号链接归一（需求 §4.5：符号链接锁不一致）。
 *
 * <p>编辑器保存路径先经 {@code toRealPath()}，后台写入用逻辑路径；若工作空间或文件
 * 本身是符号链接，两者此前会各拿一把锁。这里验证 {@link FileWriteCoordinator#lockFor}
 * 会解析符号链接，让同一文件的多种拼写落到同一把锁上。</p>
 */
@DisplayName("按路径写锁符号链接归一")
class FileWriteCoordinatorTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("已存在文件：符号链接路径与真实路径取同一把锁")
    void existingSymlinkSharesLockWithRealPath() throws Exception {
        Path real = tempDir.resolve("real");
        Files.createDirectories(real);
        Path file = real.resolve("DREAMS.md");
        Files.writeString(file, "# Dream Diary\n");

        Path link = tempDir.resolve("link-to-real");
        Files.createSymbolicLink(link, real);
        Path viaLink = link.resolve("DREAMS.md");

        assertEquals(FileWriteCoordinator.lockFor(file),
                FileWriteCoordinator.lockFor(viaLink),
                "经符号链接访问的同一文件必须与真实路径共用同一把锁");
    }

    @Test
    @DisplayName("尚未创建的文件：符号链接父目录与真实父目录取同一把锁")
    void nonExistentFileUnderSymlinkSharesLockWithRealParent() throws Exception {
        Path real = tempDir.resolve("real");
        Files.createDirectories(real);

        Path link = tempDir.resolve("link-to-real");
        Files.createSymbolicLink(link, real);

        Path viaLink = link.resolve("DREAMS.md");
        Path viaReal = real.resolve("DREAMS.md");

        assertEquals(FileWriteCoordinator.lockFor(viaReal),
                FileWriteCoordinator.lockFor(viaLink),
                "符号链接父目录下尚未创建的文件必须与真实父目录同名文件共用同一把锁");
    }

    @Test
    @DisplayName("不同文件仍取不同锁（不会因为归一而过饱和）")
    void differentFilesStillUseDifferentLocks() throws Exception {
        Path a = tempDir.resolve("A.md");
        Path b = tempDir.resolve("B.md");
        Files.writeString(a, "a");
        Files.writeString(b, "b");

        assertNotEquals(FileWriteCoordinator.lockFor(a), FileWriteCoordinator.lockFor(b),
                "不同文件不得共用同一把锁（否则写锁退化成全局互斥）");
    }
}
