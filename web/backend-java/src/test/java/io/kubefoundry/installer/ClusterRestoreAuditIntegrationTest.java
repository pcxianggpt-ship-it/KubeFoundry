package io.kubefoundry.installer;

import io.kubefoundry.cluster.Cluster;
import io.kubefoundry.cluster.ClusterRepository;
import io.kubefoundry.cluster.Node;
import io.kubefoundry.cluster.NodeRepository;
import io.kubefoundry.job.JobExecutor;
import io.kubefoundry.job.JobRepository;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:restore-audit-transaction;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=validate"
})
class ClusterRestoreAuditIntegrationTest {
    @Autowired ClusterRepository clusters;
    @Autowired NodeRepository nodes;
    @Autowired JobRepository jobs;
    @Autowired ClusterRestoreService restores;
    @SpyBean ClusterRestoreSnapshotRepository audits;
    @MockBean InstallationSnapshotService installations;
    @MockBean EtcdBackupService backups;
    @MockBean JobExecutor executor;
    Cluster cluster;
    Node node;
    final String backup = "kubefoundry-etcd-20261016T010203Z.db";
    final String digest = "a".repeat(64);

    @BeforeEach
    void fixture() throws Exception {
        cluster = new Cluster("restore-audit-" + System.nanoTime());
        ReflectionTestUtils.setField(cluster, "kubernetesVersion", "1.30.14");
        cluster.markInstallationFinished(true);
        cluster = clusters.saveAndFlush(cluster);
        node = new Node(cluster);
        node.update("cp-a", "10.0.0.1", "", "control_plane", "root", 22);
        node.completeNodeTest("kylin", "V10", "amd64");
        node = nodes.saveAndFlush(node);
        when(installations.latestInstallContext(cluster.getId())).thenReturn(
                new InstallationSnapshotService.LatestInstallContext(
                        InstallationSnapshotPayload.capture(cluster, List.of(node)), 70L, "success"));
        when(backups.forNode(any(), any())).thenReturn(List.of(new EtcdBackupService.Backup(
                node.getId(), node.getHostname(), backup, "2026-10-16T01:02:03Z", 4096, 42,
                digest, "verified", "verified")));
        clearInvocations(executor);
    }

    @AfterEach
    void cleanup() { clusters.deleteAll(); }

    @Test
    void auditFailureRollsBackJobAndNeverDispatchesRemoteWork() {
        doThrow(new DataIntegrityViolationException("audit unavailable"))
                .when(audits).saveAndFlush(any(ClusterRestoreSnapshot.class));
        assertThatThrownBy(() -> restores.start(cluster.getId(), request()))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jobs.findByClusterIdOrderByIdDesc(cluster.getId())).isEmpty();
        assertThat(audits.count()).isZero();
        verifyNoInteractions(executor);
    }

    @Test
    void committedRestoreAlwaysHasItsPinnedAuditBeforeDispatch() {
        long id = restores.start(cluster.getId(), request());
        var audit = audits.findByJobId(id).orElseThrow();
        assertThat(audit.getSourceInstallJobId()).isEqualTo(70L);
        assertThat(audit.getSnapshotJson()).contains(backup, digest, "1.30.14")
                .doesNotContain("runtimeSettings", "ciphertext");
        assertThat(jobs.findById(id).orElseThrow().getType()).isEqualTo("restore");
        verify(executor).submit(any(Runnable.class));
    }

    private ClusterRestoreService.Request request() {
        return new ClusterRestoreService.Request(node.getId(), backup, digest, true, "RESTORE " + cluster.getName());
    }
}
