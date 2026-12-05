package com.zl.ai.gladosclaw.knowledge;

import com.zl.ai.gladosclaw.testsupport.HomeSandbox;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link KnowledgeScopeStore} 单测：发号/查询/持久化/跨库拒绝/按指纹分区隔离。
 *
 * <p>本类会写 {@code user.home} 下的 {@code .glados/knowledge/}，因此显式安装
 * {@link HomeSandbox}（虽然 {@code IsolatedHomeExtension} 也会自动装，但显式调用能让
 * "这个用例碰 home"这件事在代码里可见）。指纹带 {@code System.nanoTime()} 后缀，
 * 保证用例之间不共享文件。</p>
 */
@DisplayName("KnowledgeScopeStore 测试")
class KnowledgeScopeStoreTest {

    @BeforeAll
    static void installHomeSandbox() {
        HomeSandbox.ensure();
    }

    private static String uniqueFingerprint(String prefix) {
        return prefix + "-" + System.nanoTime();
    }

    @Test
    @DisplayName("create/list：新建后立即可见，字段完整，scopeId 带 sc_ 前缀")
    void createThenList_ReturnsCreatedScope() {
        KnowledgeScopeStore store = new KnowledgeScopeStore(uniqueFingerprint("fp-scope-create"));

        KnowledgeScopeStore.Scope scope = store.create("kb1", "我的来源");

        assertEquals("我的来源", scope.name());
        assertTrue(scope.scopeId().startsWith("sc_"));
        assertEquals(19, scope.scopeId().length()); // "sc_" + 16 位随机串
        assertEquals(scope.createdAt(), scope.lastUsedAt());

        List<KnowledgeScopeStore.Scope> scopes = store.list("kb1");
        assertEquals(1, scopes.size());
        assertEquals(scope, scopes.get(0));
        assertTrue(store.list("unknown-kb").isEmpty(), "没有记录的知识库返回空列表");
    }

    @Test
    @DisplayName("create：名字为空时落到\"默认来源\"，超长名字截断到 64 字符")
    void create_NormalizesName() {
        KnowledgeScopeStore store = new KnowledgeScopeStore(uniqueFingerprint("fp-scope-name"));

        assertEquals("默认来源", store.create("kb1", null).name());
        assertEquals("默认来源", store.create("kb1", "   ").name());
        assertEquals("带空格", store.create("kb1", "  带空格  ").name());
        assertEquals(64, store.create("kb1", "x".repeat(200)).name().length());
    }

    @Test
    @DisplayName("持久化：新实例重新加载后仍能查到同一 scopeId")
    void create_PersistsAcrossInstances() throws Exception {
        String fingerprint = uniqueFingerprint("fp-scope-persist");
        KnowledgeScopeStore store = new KnowledgeScopeStore(fingerprint);
        KnowledgeScopeStore.Scope scope = store.create("kb1", "跨实例来源");

        KnowledgeScopeStore reloaded = new KnowledgeScopeStore(fingerprint);

        assertEquals(1, reloaded.list("kb1").size());
        assertDoesNotThrow(() -> reloaded.require("kb1", scope.scopeId()));
        assertEquals("跨实例来源", reloaded.require("kb1", scope.scopeId()).name());
    }

    @Test
    @DisplayName("require：未知 scopeId 与跨库 scopeId 都抛 scope_not_found")
    void require_RejectsUnknownAndCrossKb() throws Exception {
        KnowledgeScopeStore store = new KnowledgeScopeStore(uniqueFingerprint("fp-scope-require"));
        KnowledgeScopeStore.Scope scopeOfKb1 = store.create("kb1", "kb1 来源");
        store.create("kb2", "kb2 来源");

        KnowledgeBaseException unknown = assertThrows(KnowledgeBaseException.class,
                () -> store.require("kb1", "sc_does_not_exist"));
        assertEquals("scope_not_found", unknown.error().code());
        assertEquals("来源范围不存在或不属于该知识库", unknown.error().message());
        assertFalse(unknown.error().retryable());

        KnowledgeBaseException crossKb = assertThrows(KnowledgeBaseException.class,
                () -> store.require("kb2", scopeOfKb1.scopeId()));
        assertEquals("scope_not_found", crossKb.error().code(),
                "A 库的 scopeId 不得在 B 库上被接受");
    }

    @Test
    @DisplayName("create：同名两次得到不同 scopeId（同名来源必须是两个范围）")
    void create_SameNameProducesDistinctIds() {
        KnowledgeScopeStore store = new KnowledgeScopeStore(uniqueFingerprint("fp-scope-dup"));

        KnowledgeScopeStore.Scope first = store.create("kb1", "同名");
        KnowledgeScopeStore.Scope second = store.create("kb1", "同名");

        assertNotEquals(first.scopeId(), second.scopeId());
        assertEquals(2, store.list("kb1").size());
    }

    @Test
    @DisplayName("touch：更新 lastUsedAt 并落盘；未知 scopeId 是 no-op")
    void touch_UpdatesLastUsedAtAndPersists() {
        String fingerprint = uniqueFingerprint("fp-scope-touch");
        KnowledgeScopeStore store = new KnowledgeScopeStore(fingerprint);
        KnowledgeScopeStore.Scope scope = store.create("kb1", "来源");

        store.touch("kb1", scope.scopeId());
        store.touch("kb1", "sc_unknown"); // no-op，不应抛异常

        KnowledgeScopeStore.Scope touched = new KnowledgeScopeStore(fingerprint)
                .list("kb1").get(0);
        assertEquals(scope.scopeId(), touched.scopeId());
        assertEquals(scope.createdAt(), touched.createdAt(), "touch 不应改动 createdAt");
        assertTrue(touched.lastUsedAt() >= scope.lastUsedAt());
        assertEquals(1, store.list("kb1").size());
    }

    @Test
    @DisplayName("removeBase：清空该库的来源范围并落盘，其他库不受影响")
    void removeBase_ClearsOnlyTargetKb() {
        String fingerprint = uniqueFingerprint("fp-scope-remove");
        KnowledgeScopeStore store = new KnowledgeScopeStore(fingerprint);
        store.create("kb1", "kb1 来源");
        store.create("kb2", "kb2 来源");

        store.removeBase("kb1");
        store.removeBase("kb-nonexistent"); // 无变化时不落盘，也不抛异常

        assertTrue(store.list("kb1").isEmpty());
        assertEquals(1, store.list("kb2").size());
        assertTrue(new KnowledgeScopeStore(fingerprint).list("kb1").isEmpty(),
                "删除必须落盘，重新加载后仍为空");
    }

    @Test
    @DisplayName("分区隔离：不同指纹的登记表互不可见")
    void differentFingerprints_AreIsolatedPartitions() {
        String fpA = uniqueFingerprint("fp-scope-a");
        String fpB = uniqueFingerprint("fp-scope-b");
        KnowledgeScopeStore storeA = new KnowledgeScopeStore(fpA);
        KnowledgeScopeStore storeB = new KnowledgeScopeStore(fpB);

        storeA.create("kb1", "A 分区来源");

        assertEquals(1, storeA.list("kb1").size());
        assertTrue(storeB.list("kb1").isEmpty(), "不同指纹分区不应看到对方的来源范围");
        assertTrue(new KnowledgeScopeStore(fpB).list("kb1").isEmpty());
    }

    @Test
    @DisplayName("list：返回不可变副本，外部修改不影响内部状态")
    void list_ReturnsImmutableCopy() {
        KnowledgeScopeStore store = new KnowledgeScopeStore(uniqueFingerprint("fp-scope-immutable"));
        store.create("kb1", "来源");

        List<KnowledgeScopeStore.Scope> scopes = store.list("kb1");
        assertThrows(UnsupportedOperationException.class,
                () -> scopes.add(new KnowledgeScopeStore.Scope("sc_x", "x", 0L, 0L)));
    }
}
