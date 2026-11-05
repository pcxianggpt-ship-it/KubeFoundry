package io.kubefactory.installer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.kubefactory.cluster.Cluster;
import io.kubefactory.cluster.ClusterRepository;
import io.kubefactory.cluster.Node;
import io.kubefactory.cluster.NodeRepository;
import io.kubefactory.ssh.SshClientFactory;
import io.kubefactory.ssh.SshConnectionSpec;
import io.kubefactory.ssh.SshService;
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

/** 显式启用的真实备份扫描：不上传工具、不创建暂存目录、不执行恢复。 */
@EnabledIfEnvironmentVariable(named = "KF_ACCEPTANCE_ETCD_HOST", matches = ".+")
class EtcdBackupAcceptanceTest {
    @Test
    void scansRealManagedBackupsWithoutCreatingInspectionTools() throws Exception {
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
            EtcdBackupService service = new EtcdBackupService(clusters, nodes, sessions, ssh, scripts);
            String inspectionDirectories = "if [ -d /var/lib/kubefactory/etcd-inspect ]; then "
                    + "find /var/lib/kubefactory/etcd-inspect -mindepth 1 -maxdepth 1 -print | sort; fi";
            var before = sessions.withSession(cluster, control, session -> ssh.execute(session,
                    inspectionDirectories, Duration.ofSeconds(15)));
            assertThat(before.exitCode()).isZero();
            EtcdBackupService.Catalog catalog = service.list(42L);
            assertThat(catalog.errors()).isEmpty();
            assertThat(catalog.restoreSupported()).isTrue();
            assertThat(catalog.items()).isNotEmpty().anySatisfy(backup -> {
                assertThat(backup.integrity()).isEqualTo("verified");
                assertThat(backup.sha256()).matches("[a-f0-9]{64}");
                assertThat(backup.revision()).isPositive();
                assertThat(backup.bytes()).isPositive();
            });
            var after = sessions.withSession(cluster, control, session -> ssh.execute(session,
                    inspectionDirectories,
                    Duration.ofSeconds(15)));
            assertThat(after.exitCode()).isZero();
            assertThat(after.stdout()).isEqualTo(before.stdout());
        } finally { Arrays.fill(password, '\0'); }
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("缺少验收环境变量: " + name);
        return value;
    }
}
