package com.zl.ai.gladosclaw.evolution.reflection;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ProposalStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void restoresProposalAndApprovalState() {
        ProposalStore store = new ProposalStore(tempDir);
        RepairProposal proposal = RepairProposal.descriptionRewrite(
                "tool", "summary", "cause", "new description", "old description");
        proposal.approve("reviewed");
        store.save(List.of(proposal));

        List<RepairProposal> restored = new ProposalStore(tempDir).load();

        assertEquals(1, restored.size());
        assertEquals(proposal.getProposalId(), restored.get(0).getProposalId());
        assertEquals(RepairProposal.Status.APPROVED, restored.get(0).getStatus());
        assertEquals("reviewed", restored.get(0).getReviewNote());
    }
}
