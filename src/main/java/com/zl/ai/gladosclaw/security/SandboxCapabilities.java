package com.zl.ai.gladosclaw.security;

import java.util.List;

/**
 * The concrete boundary a platform's process sandbox can actually enforce
 * (§4.0 of the security model).
 *
 * <p>This replaces the old {@code isAvailable()} boolean — which only answered
 * "is a backend present?" — with a per-dimension capability matrix. Every field
 * must be backed by a tested behaviour, never inferred from "a tool exists".
 * Anything the platform cannot do must be reported as {@code false} plus a
 * {@code knownGaps} entry, so the approval layer and the UI never mistake
 * "sandbox present" for "sandbox protects".</p>
 *
 * @param fileWriteConfined whether writes are confined to the workspace root
 * @param fileReadConfined  whether reads are confined; {@code false} means reads
 *                          are wide open, {@code partial} means only sensitive
 *                          paths are masked (never {@code true} on current
 *                          platforms — see §4.0)
 * @param networkConfined   whether network access can be isolated
 * @param processConfined   whether child-process creation / escape is controlled
 * @param deleteConfined    whether deletion is limited to the authorized roots
 * @param enforcement       FULL / PARTIAL / NONE
 * @param backend           bwrap / seatbelt / windows-acl / none
 * @param knownGaps         human-readable known gaps, surfaced to UI and audit
 */
public record SandboxCapabilities(
        boolean fileWriteConfined,
        ReadConfined fileReadConfined,
        boolean networkConfined,
        boolean processConfined,
        boolean deleteConfined,
        ProcessSandboxProvider.Enforcement enforcement,
        String backend,
        List<String> knownGaps) {

    /** Read-confinement level; the honest three-state answer (§4.0). */
    public enum ReadConfined { NONE, PARTIAL, FULL }

    public SandboxCapabilities {
        fileReadConfined = fileReadConfined == null ? ReadConfined.NONE : fileReadConfined;
        enforcement = enforcement == null ? ProcessSandboxProvider.Enforcement.NONE : enforcement;
        backend = backend == null || backend.isBlank() ? "none" : backend;
        knownGaps = knownGaps == null ? List.of() : List.copyOf(knownGaps);
    }

    /** True when any boundary exists (enforcement != NONE). */
    public boolean anyConfinement() {
        return enforcement != ProcessSandboxProvider.Enforcement.NONE;
    }

    /** True when writes are confined inside the workspace. */
    public boolean writesConfined() {
        return fileWriteConfined;
    }

    /** A human-readable single-line summary for diagnostics and the UI. */
    public String describe() {
        return "backend=" + backend
                + ", enforcement=" + enforcement
                + ", write=" + (fileWriteConfined ? "confined" : "open")
                + ", read=" + fileReadConfined.name().toLowerCase(java.util.Locale.ROOT)
                + ", network=" + (networkConfined ? "confined" : "open")
                + ", process=" + (processConfined ? "confined" : "open")
                + ", delete=" + (deleteConfined ? "confined" : "open");
    }
}
