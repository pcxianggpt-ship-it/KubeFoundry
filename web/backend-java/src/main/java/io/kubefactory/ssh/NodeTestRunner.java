package io.kubefactory.ssh;

import io.kubefactory.cluster.Node;

public interface NodeTestRunner {
    NodeProbe test(
            Node node,
            char[] password,
            ClusterKeyMaterial clusterKey,
            PhaseReporter reporter,
            long expectedConfigVersion) throws Exception;

    @FunctionalInterface
    interface PhaseReporter {
        void report(String phase);
    }
}
