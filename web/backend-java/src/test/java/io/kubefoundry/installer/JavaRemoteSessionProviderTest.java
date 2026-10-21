package io.kubefoundry.installer;

import io.kubefoundry.cluster.Cluster;
import io.kubefoundry.cluster.Node;
import io.kubefoundry.ssh.*;
import java.security.KeyPair;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class JavaRemoteSessionProviderTest {
    @Test
    void verifiesEachNewInstallationSessionBeforeWorkAndClosesOnFailure() throws Exception {
        Cluster cluster = mock(Cluster.class);
        Node node = mock(Node.class);
        when(cluster.getId()).thenReturn(1L);
        when(node.getSshUser()).thenReturn("installer");
        when(node.getIp()).thenReturn("127.0.0.1");
        when(node.getSshPort()).thenReturn(22);
        ClusterKeyService keys = mock(ClusterKeyService.class);
        ClusterKeyMaterial key = mock(ClusterKeyMaterial.class);
        when(keys.getOrCreate(1L)).thenReturn(key);
        when(key.keyPair()).thenReturn(new KeyPair(null, null));
        HostFingerprintVerifier fingerprints = mock(HostFingerprintVerifier.class);
        SshService ssh = mock(SshService.class);
        SshSession session = mock(SshSession.class);
        RemoteSessionProvider.SessionWork work = mock(RemoteSessionProvider.SessionWork.class);
        SshCommandResult success = new SshCommandResult(0, "done", "");
        when(work.apply(session)).thenReturn(success);
        try (var clients = mockConstruction(SshClientFactory.class, (client, context) ->
                when(client.connectWithKey(any(), any())).thenReturn(session))) {
            var provider = new JavaRemoteSessionProvider(keys, fingerprints, ssh);
            assertThat(provider.withSession(cluster, node, work)).isSameAs(success);
            doThrow(new SshPrivilegeException("免密 sudo 权限已撤销")).when(ssh).requireRootAccess(session);
            assertThatThrownBy(() -> provider.withSession(cluster, node, work))
                    .isInstanceOf(SshPrivilegeException.class);
            assertThat(clients.constructed()).hasSize(2);
            var order = inOrder(ssh, work, session);
            order.verify(ssh).requireRootAccess(session);
            order.verify(work).apply(session);
            order.verify(session).close();
            order.verify(ssh).requireRootAccess(session);
            order.verify(session).close();
            verifyNoMoreInteractions(work);
        }
    }
}
