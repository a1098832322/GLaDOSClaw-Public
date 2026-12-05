package com.zl.ai.gladosclaw.util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * 跨组件的按路径写锁（需求 §10.4）。
 *
 * <p>同一个文件可能被两条互不知晓的链路写入：用户在 Web 工作空间编辑器里保存
 * {@code DREAMS.md}，后台梦境整理同时向同一个文件追加日记。两边各自
 * {@code synchronized} 自己的对象锁是无效的——锁的不是同一个对象，于是仍然会出现
 * "用户保存覆盖刚生成的日记"或"后台追加覆盖用户手工修改"。</p>
 *
 * <p>本协调器按规范化绝对路径做条带锁：同一路径的版本比较与写入落在同一把监视器上，
 * 不同路径互不阻塞。条带数固定，避免为每个路径维护一张可增长的表。</p>
 */
public final class FileWriteCoordinator {

    /** 条带数：2 的幂，取模用位运算。 */
    private static final int STRIPES = 64;

    private static final Object[] LOCKS = new Object[STRIPES];

    static {
        for (int i = 0; i < LOCKS.length; i++) {
            LOCKS[i] = new Object();
        }
    }

    private FileWriteCoordinator() {
    }

    /**
     * 取目标路径对应的监视器。
     *
     * <p>路径先规范化：同一个文件的相对路径、{@code ..} 形式与绝对路径必须落到
     * 同一把锁上，否则协调器等于没接。此外还要解析符号链接：编辑器保存路径先经
     * {@code toRealPath()}，后台写入用逻辑路径，若工作空间或文件本身是符号链接，
     * 两者会各拿一把锁，冲突检测形同虚设（需求 §4.5：符号链接锁不一致）。</p>
     */
    public static Object lockFor(Path target) {
        if (target == null) throw new IllegalArgumentException("target path is required");
        String key = canonicalKey(target);
        return LOCKS[Math.floorMod(key.hashCode(), STRIPES)];
    }

    /**
     * 把目标路径归一成“解析符号链接后的绝对路径”字符串，用作锁键。
     *
     * <p>文件已存在时直接 {@code toRealPath()}；文件还不存在时解析最近已存在祖先的
     * 真实路径再拼回剩余段——这样“经符号链接访问的新文件”与“真实路径下的同名文件”
     * 也落在同一把锁上。任何解析失败都退回规范化绝对路径，锁只会更保守、不会失效。</p>
     */
    private static String canonicalKey(Path target) {
        Path abs = target.toAbsolutePath().normalize();
        try {
            if (Files.exists(abs)) {
                return abs.toRealPath().toString();
            }
            Path existing = abs;
            Deque<Path> suffix = new ArrayDeque<>();
            while (existing != null && !Files.exists(existing)) {
                Path name = existing.getFileName();
                if (name == null) break;
                suffix.push(name);
                existing = existing.getParent();
            }
            if (existing == null) return abs.toString();
            Path real = existing.toRealPath();
            while (!suffix.isEmpty()) {
                real = real.resolve(suffix.pop());
            }
            return real.normalize().toString();
        } catch (IOException e) {
            return abs.toString();
        }
    }
}
