package io.kubefactory.installer;

import io.kubefactory.cluster.Cluster;
import io.kubefactory.cluster.Node;
import io.kubefactory.ssh.SshCommandResult;
import io.kubefactory.ssh.SshSession;

@FunctionalInterface
public interface RemoteSessionProvider {
    SshCommandResult withSession(Cluster cluster, Node node, SessionWork work) throws Exception;

    @FunctionalInterface
    interface SessionWork {
        SshCommandResult apply(SshSession session) throws Exception;
    }
}
