package com.zl.ai.gladosclaw.capability;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class CapabilityPackScopeTest {
    @Test
    void promptIsByteStableSortedAndBudgeted(@TempDir Path temp) {
        var first = new CapabilityPackLoader(temp).load(new PackValidator()).packs().stream()
                .filter(pack -> pack.manifest().getId().equals("writing")).findFirst().orElseThrow();
        var second = new CapabilityPackLoader(temp).load(new PackValidator()).packs().stream()
                .filter(pack -> pack.manifest().getId().equals("coding")).findFirst().orElseThrow();
        var snapshot = new CapabilityPackScope.Snapshot(List.of(
                new CapabilityPackScope.Entry(first, temp), new CapabilityPackScope.Entry(second, temp)), true);
        String a = CapabilityPackSection.render(snapshot);
        String b = CapabilityPackSection.render(snapshot);
        assertEquals(a, b);
        assertTrue(a.indexOf("coding") < a.indexOf("writing"));
        assertTrue(a.contains("交付前验收"));
        assertFalse(a.matches("(?s).*\\b20[0-9]{2}-[01][0-9]-[0-3][0-9]T[0-9]{2}:.*"), () -> a);
        assertTrue(CapabilityPackSection.render(snapshot.withoutChecklist()).contains("优先级"));
        assertFalse(CapabilityPackSection.render(snapshot.withoutChecklist()).contains("- [ ]"));
    }

    @Test
    void scopeDoesNotLeakAcrossReusedThreads() throws Exception {
        var pack = new CapabilityPackLoader(Path.of("/nonexistent-test-packs")).load(new PackValidator()).packs().stream()
                .filter(item -> item.manifest().getId().equals("writing")).findFirst().orElseThrow();
        try (var ignored = CapabilityPackScope.install(new CapabilityPackScope.Snapshot(
                List.of(new CapabilityPackScope.Entry(pack, null)), true))) {
            assertEquals(1, CapabilityPackScope.current().packs().size());
        }
        assertTrue(CapabilityPackScope.current().packs().isEmpty());
        AtomicReference<Integer> count = new AtomicReference<>();
        Thread thread = new Thread(() -> count.set(CapabilityPackScope.current().packs().size()));
        thread.start(); thread.join();
        assertEquals(0, count.get());
    }
}
