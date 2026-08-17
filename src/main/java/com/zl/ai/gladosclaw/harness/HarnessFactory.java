package com.zl.ai.gladosclaw.harness;

import com.zl.ai.gladosclaw.harness.graph.GraphBasedHarness;
import com.zl.ai.gladosclaw.harness.loop.LoopBasedHarness;
import com.zl.ai.gladosclaw.harness.microkernel.MicrokernelHarness;
import com.zl.ai.gladosclaw.harness.multi.MultiAgentHarness;

/**
 * Harness 工厂：按架构类型实例化对应实现。
 */
public class HarnessFactory {

    public Harness instantiate(ArchitectureType type, HarnessConfig config, HarnessComponents components) {
        return switch (type) {
            case LOOP -> new LoopBasedHarness(components, config);
            case GRAPH -> new GraphBasedHarness(components, config);
            case MICROKERNEL -> new MicrokernelHarness(components, config);
            case MULTI_AGENT -> new MultiAgentHarness(components, config);
        };
    }
}
