package io.kubefoundry.installer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.kubefoundry.cluster.Cluster;
import io.kubefoundry.cluster.ClusterRepository;
import io.kubefoundry.cluster.Node;
import io.kubefoundry.cluster.NodeRepository;
import io.kubefoundry.ssh.SshClientFactory;
import io.kubefoundry.ssh.SshConnectionSpec;
import io.kubefoundry.ssh.SshService;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.digest.BuiltinDigests;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 显式启用的真实备份扫描：仅写入并清理私有工具暂存，不执行恢复。 */
@EnabledIfEnvironmentVariable(named = "KF_ACCEPTANCE_ETCD_HOST", matches = ".+")
class EtcdBackupAcceptanceTest {
    @Test
    void scansRealManagedBackupsAndCleansInspectionTools() throws Exception {
        String host = required("KF_ACCEPTANCE_ETCD_HOST");
        Map<String, List<String>> fingerprints = new ObjectMapper().readValue(
                required("KF_ACCEPTANCE_SSH_FINGERPRINTS"), new TypeReference<>() { });
        List<String> accepted = fingerprints.get(host);
        assertThat(accepted).isNotEmpty();
        char[] password = required("KF_ACCEPTANCE_SSH_PASSWORD").toCharArray();
        try (SshClientFactory clients = new SshClientFactory((session, address, key) ->
                accepted.contains(KeyUtils.getFingerPrint(BuiltinDigests.sha256, key)))) {
            SshService ssh = new SshService();
            SshConnectionSpec connection = new SshConnectionSpec(host, 22,
                    required("KF_ACCEPTANCE_SSH_USER"), Duration.ofSeconds(8), Duration.ofSeconds(8));
            RemoteSessionProvider sessions = (cluster, node, work) -> {
                try (var session = clients.connectWithPassword(connection, password)) {
                    ssh.requireRootAccess(session);
                    return work.apply(session);
                }
            };
            Cluster cluster = mock(Cluster.class);
            when(cluster.getId()).thenReturn(42L);
            Node control = mock(Node.class);
            when(control.getId()).thenReturn(1L);
            when(control.getHostname()).thenReturn("acceptance-control");
            when(control.hasRole("control_plane")).thenReturn(true);
            when(control.getArchitecture()).thenReturn("amd64");
            ClusterRepository clusters = mock(ClusterRepository.class);
            NodeRepository nodes = mock(NodeRepository.class);
            when(clusters.findById(42L)).thenReturn(Optional.of(cluster));
            when(nodes.findByClusterIdOrderById(42L)).thenReturn(List.of(control));
            EtcdRestoreScripts scripts = new EtcdRestoreScripts(
                    Path.of(System.getProperty("user.dir")).toAbsolutePath().toString());
            EtcdBackupService service = new EtcdBackupService(clusters, nodes, sessions, ssh, scripts,
                    new EtcdRestoreTools(ssh, scripts));
            EtcdBackupService.Catalog catalog = service.list(42L);
            assertThat(catalog.errors()).isEmpty();
            assertThat(catalog.restoreSupported()).isTrue();
            assertThat(catalog.items()).isNotEmpty().anySatisfy(backup -> {
                assertThat(backup.integrity()).isEqualTo("verified");
                assertThat(backup.sha256()).matches("[a-f0-9]{64}");
                assertThat(backup.revision()).isPositive();
                assertThat(backup.bytes()).isPositive();
            });
            var cleanup = sessions.withSession(cluster, control, session -> ssh.execute(session,
                    "find /var/lib/kubefoundry/etcd-inspect -mindepth 1 -maxdepth 1 -print",
                    Duration.ofSeconds(15)));
            assertThat(cleanup.exitCode()).isZero();
            assertThat(cleanup.stdout()).isEmpty();
        } finally { Arrays.fill(password, '\0'); }
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("缺少验收环境变量: " + name);
        return value;
    }
}
