package io.kubefactory.installer;

import io.kubefactory.cluster.Node;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class EtcdBackupServiceTest {
    @Test
    void acceptsLegacyAndNewBackupIdentifiersWithoutAssumingPrefixLength() {
        Node node = mock(Node.class);
        when(node.getId()).thenReturn(10L);
        when(node.getHostname()).thenReturn("cp-a");
        String digest = "a".repeat(64);
        var values = EtcdBackupService.parse(node,
                "__KF_BACKUP__kubefoundry-etcd-20261016T010203Z.db|4096|42|" + digest + "|verified\n"
                + "__KF_BACKUP__kubefactory-etcd-20261016T010204Z.db|4096|43|" + digest + "|verified\n");
        assertThat(values).extracting(EtcdBackupService.Backup::createdAt)
                .containsExactly("2026-10-16T01:02:03Z", "2026-10-16T01:02:04Z");
        assertThat(EtcdBackupService.validId("kubefoundry-etcd-20261016T010203Z.db")).isTrue();
        assertThat(EtcdBackupService.validId("../kubefoundry-etcd-20261016T010203Z.db")).isFalse();
    }
    @Test void publishedImportWithoutACurrentSuccessfulSourceRemainsVisibleButCannotBeSelectedForRestore() throws Exception {
        var cluster = mock(io.kubefactory.cluster.Cluster.class);
        when(cluster.getId()).thenReturn(1L);
        var node = mock(Node.class);
        when(node.getId()).thenReturn(10L);
        when(node.getHostname()).thenReturn("cp-a");
        String id = "kubefactory-etcd-20261021T010203Z.db", digest = "a".repeat(64);
        var sessions = mock(RemoteSessionProvider.class);
        when(sessions.withSession(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new io.kubefactory.ssh.SshCommandResult(0, "__KF_BACKUP__" + id + "|4096|42|" + digest + "|verified\n", ""));
        var service = new EtcdBackupService(null, null, sessions, null, null, null);
        var imports = mock(EtcdSnapshotImportRepository.class);
        var installations = mock(InstallationSnapshotService.class);
        service.imports(imports);
        service.installations(installations);
        var upload = new EtcdImportStorage.Upload(java.util.UUID.randomUUID().toString(), java.nio.file.Path.of("unused"), digest, 4096, "original.db");
        var record = new EtcdSnapshotImport(upload, 1L, 99L, 70L);
        record.registering(id);
        record.state("failed", "登记结果未确认");
        when(imports.findByClusterIdOrderByCreatedAtDesc(1L)).thenReturn(java.util.List.of(record));
        when(installations.latestInstallContext(1L)).thenReturn(new InstallationSnapshotService.LatestInstallContext(null, 70L, "success"));
        var failed = service.forNode(cluster, node).get(0);
        assertThat(failed.integrity()).isEqualTo("verified");
        assertThat(failed.source()).isEqualTo("imported");
        assertThat(failed.createdAt()).isNull();
        assertThat(failed.sourceValidated()).isFalse();
        record.ready(id, null);
        assertThat(service.forNode(cluster, node).get(0).sourceValidated()).isTrue();
        when(installations.latestInstallContext(1L)).thenReturn(new InstallationSnapshotService.LatestInstallContext(null, 71L, "success"));
        assertThat(service.forNode(cluster, node).get(0).sourceValidated()).isFalse();
    }

    @Test
    void acceptsOnlyTheManagedProtocolAndStrictUtcTimestamp() {
        Node node = mock(Node.class);
        when(node.getId()).thenReturn(10L);
        when(node.getHostname()).thenReturn("cp-a");
        String digest = "a".repeat(64);
        var values = EtcdBackupService.parse(node, "login banner\n"
                + "__KF_BACKUP__kubefactory-etcd-20261016T010203Z.db|4096|42|" + digest + "|verified\n"
                + "__KF_BACKUP__kubefactory-etcd-20261015T010203Z.db|0|0||invalid\n"
                + "__KF_BACKUP__../../etc/shadow|4096|42|" + digest + "|verified\n"
                + "__KF_BACKUP__kubefactory-etcd-20261332T010203Z.db|4096|42|" + digest + "|verified\n"
                + "__KF_BACKUP__kubefactory-etcd-20261016T010204Z.db|4096|42|secret|verified\n");
        assertThat(values).hasSize(3);
        assertThat(values.get(0).createdAt()).isEqualTo("2026-10-16T01:02:03Z");
        assertThat(values.get(0).revision()).isEqualTo(42);
        assertThat(values.get(0).sha256()).isEqualTo(digest);
        assertThat(values.get(1).integrity()).isEqualTo("invalid");
        assertThat(values.get(2).integrity()).isEqualTo("invalid");
        assertThat(values.get(2).sha256()).isEmpty();
    }
}
