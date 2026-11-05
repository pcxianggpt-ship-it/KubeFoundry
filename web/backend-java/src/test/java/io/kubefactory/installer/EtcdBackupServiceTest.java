package io.kubefactory.installer;

import io.kubefactory.cluster.Node;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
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
                "__KF_BACKUP__kubefoundry-etcd-20261016T010203Z.db|4096|" + status("{\"revision\":42}") + "|" + digest + "|verified\n"
                + "__KF_BACKUP__kubefactory-etcd-20261016T010204Z.db|4096|" + status("{\"revision\":43}") + "|" + digest + "|verified\n");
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
                .thenReturn(new io.kubefactory.ssh.SshCommandResult(0, "__KF_BACKUP__" + id + "|4096|" + status("{\"revision\":42}") + "|" + digest + "|verified\n", ""));
        var service = new EtcdBackupService(null, null, sessions, null, null);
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
        String metadata = status("{\"revision\":42}");
        var values = EtcdBackupService.parse(node, "login banner\n"
                + "__KF_BACKUP__kubefactory-etcd-20261016T010203Z.db|4096|" + metadata + "|" + digest + "|verified\n"
                + "__KF_BACKUP__kubefactory-etcd-20261015T010203Z.db|0|0||invalid\n"
                + "__KF_BACKUP__../../etc/shadow|4096|" + metadata + "|" + digest + "|verified\n"
                + "__KF_BACKUP__kubefactory-etcd-20261332T010203Z.db|4096|" + metadata + "|" + digest + "|verified\n"
                + "__KF_BACKUP__kubefactory-etcd-20261016T010204Z.db|4096|" + metadata + "|secret|verified\n");
        assertThat(values).hasSize(3);
        assertThat(values.get(0).createdAt()).isEqualTo("2026-10-16T01:02:03Z");
        assertThat(values.get(0).revision()).isEqualTo(42);
        assertThat(values.get(0).sha256()).isEqualTo(digest);
        assertThat(values.get(1).integrity()).isEqualTo("invalid");
        assertThat(values.get(2).integrity()).isEqualTo("invalid");
        assertThat(values.get(2).sha256()).isEmpty();
    }

    @Test
    void scansWithoutArchitectureMediaUploadsOrInspectionDirectories() throws Exception {
        var cluster = mock(io.kubefactory.cluster.Cluster.class);
        var node = mock(Node.class);
        var session = mock(io.kubefactory.ssh.SshSession.class);
        var sessions = mock(RemoteSessionProvider.class);
        var ssh = mock(io.kubefactory.ssh.SshService.class);
        var scripts = mock(EtcdRestoreScripts.class);
        when(sessions.withSession(eq(cluster), eq(node), any())).thenAnswer(invocation ->
                invocation.<RemoteSessionProvider.SessionWork>getArgument(2).apply(session));
        when(scripts.command(java.util.Map.of("KF_RESTORE_ACTION", "list"))).thenReturn("scan backups");
        when(ssh.execute(eq(session), eq("scan backups"), any())).thenReturn(new io.kubefactory.ssh.SshCommandResult(0,
                "__KF_BACKUP__kubefactory-etcd-20261016T010203Z.db|4096|" + status("{\"revision\":42}")
                        + "|" + "a".repeat(64) + "|verified\n", ""));
        var service = new EtcdBackupService(null, null, sessions, ssh, scripts);
        assertThat(service.forNode(cluster, node)).singleElement().satisfies(backup -> {
            assertThat(backup.integrity()).isEqualTo("verified");
            assertThat(backup.revision()).isEqualTo(42);
        });
        verify(scripts).command(java.util.Map.of("KF_RESTORE_ACTION", "list"));
        verify(ssh).execute(eq(session), eq("scan backups"), any());
        verifyNoMoreInteractions(ssh, scripts);
    }

    @Test
    void rejectsMalformedOrAmbiguousStatusWithoutHidingTheBackup() {
        var node = mock(Node.class);
        for (String json : java.util.List.of("", "null", "[]", "{}", "{\"revision\":\"42\"}",
                "{\"revision\":0}", "{\"revision\":-1}", "{\"revision\":1.5}",
                "{\"revision\":1000000000000000000}", "{\"revision\":42,\"revision\":43}",
                "{\"revision\":42} garbage", "{\"revision\":42} {}", "{\"revision\":42")) {
            var values = EtcdBackupService.parse(node, "__KF_BACKUP__kubefactory-etcd-20261016T010203Z.db|4096|"
                    + status(json) + "|" + "a".repeat(64) + "|verified\n");
            assertThat(values).as(json).singleElement().satisfies(backup -> {
                assertThat(backup.integrity()).isEqualTo("invalid");
                assertThat(backup.revision()).isZero();
                assertThat(backup.sha256()).isEmpty();
            });
        }
    }

    private static String status(String json) {
        return Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }
}
