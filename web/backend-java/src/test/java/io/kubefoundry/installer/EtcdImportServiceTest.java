package io.kubefoundry.installer;

import io.kubefoundry.cluster.*;
import io.kubefoundry.job.*;
import io.kubefoundry.ssh.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EtcdImportServiceTest {
    @TempDir Path directory;
    ClusterRepository clusters = mock(ClusterRepository.class);
    NodeRepository nodes = mock(NodeRepository.class);
    InstallationSnapshotService installations = mock(InstallationSnapshotService.class);
    EtcdSnapshotImportRepository imports = mock(EtcdSnapshotImportRepository.class);
    InstallerAdmission admission = mock(InstallerAdmission.class);
    JobService jobs = mock(JobService.class);
    EventService events = mock(EventService.class);
    EtcdBackupService backups = mock(EtcdBackupService.class);
    EtcdRestoreTools tools = mock(EtcdRestoreTools.class);
    RemoteSessionProvider sessions = mock(RemoteSessionProvider.class);
    SshService ssh = mock(SshService.class);
    KubernetesSnapshotIdentity identity = mock(KubernetesSnapshotIdentity.class);
    Map<String, EtcdSnapshotImport> records = new HashMap<>();
    EtcdImportStorage storage;
    EtcdImportService service;
    Cluster cluster;
    Node control;
    InstallationSnapshotService.LatestInstallContext context;
    JobService.JobDefinition definition;
    boolean cleanupFails;
    int registrations;
    String revision = "42";

    @BeforeEach void fixture() throws Exception {
        cluster = new Cluster("original");
        ReflectionTestUtils.setField(cluster, "id", 1L);
        ReflectionTestUtils.setField(cluster, "kubernetesVersion", "1.30.14");
        cluster.markInstallationFinished(true);
        control = new Node(cluster);
        ReflectionTestUtils.setField(control, "id", 10L);
        control.update("cp-a", "10.0.0.1", "", "control_plane", "root", 22);
        context = new InstallationSnapshotService.LatestInstallContext(InstallationSnapshotPayload.capture(cluster, List.of(control)), 70L, "success");
        when(clusters.findById(1L)).thenReturn(Optional.of(cluster));
        when(nodes.findByClusterIdOrderById(1L)).thenReturn(List.of(control));
        when(installations.latestInstallContext(1L)).thenReturn(context);
        when(installations.payloadForJob(70L)).thenReturn(context.payload());
        when(imports.findById(anyString())).thenAnswer(call -> Optional.ofNullable(records.get(call.getArgument(0))));
        when(imports.findByClusterIdOrderByCreatedAtDesc(1L)).thenAnswer(call -> new ArrayList<>(records.values()));
        when(imports.saveAndFlush(any())).thenAnswer(call -> {
            EtcdSnapshotImport value = call.getArgument(0); records.put(value.getId(), value); return value;
        });
        when(admission.submit(eq(1L), any(LongSupplier.class))).thenAnswer(call -> call.getArgument(1, LongSupplier.class).getAsLong());
        when(jobs.submit(any())).thenAnswer(call -> { definition = call.getArgument(0); return 99L; });
        var stage = mock(EtcdRestoreTools.Stage.class);
        when(stage.directory()).thenReturn("/var/lib/kubefoundry/jobs/99/etcd-restore/tools");
        when(tools.job(any(), any(), eq(99L))).thenReturn(stage);
        when(sessions.withSession(any(), any(), any())).thenAnswer(call ->
                call.getArgument(2, RemoteSessionProvider.SessionWork.class).apply(mock(SshSession.class)));
        when(ssh.execute(any(), anyString(), any())).thenAnswer(call -> {
            String command = call.getArgument(1);
            var record = records.values().iterator().next();
            if (command.contains("KF_IMPORT_ACTION='inspect'")) return new SshCommandResult(0,
                    "__KF_CLUSTER_INFO__private-info\n__KF_KUBEADM__private-config\n__KF_NODES__private-nodes\n__KF_CA__private-ca\n__KF_REVISION__" + revision + "\n", "");
            if (command.contains("KF_IMPORT_ACTION='register'")) {
                registrations++;
                assertThat(record.getStatus()).isEqualTo("registering");
                assertThat(record.getBackupId()).matches("kubefoundry-etcd-[0-9]{8}T[0-9]{6}Z\\.db");
                return new SshCommandResult(0, "__KF_BACKUP_ID__" + record.getBackupId() + "\n", "");
            }
            if (cleanupFails && command.contains("KF_IMPORT_ACTION='cleanup'")) return new SshCommandResult(1, "", "private-error");
            return new SshCommandResult(0, "", "");
        });
        storage = new EtcdImportStorage(directory.toString(), 4096, 16384);
        service = new EtcdImportService(clusters, nodes, installations, imports, storage, admission,
                jobs, mock(JobExecutor.class), events, backups, tools, sessions, ssh, identity, System.getProperty("user.dir"));
    }

    EtcdImportService.Accepted accept() throws Exception {
        return service.start(1, new MockMultipartFile("file", "original.db", "application/octet-stream", "private-snapshot".getBytes()));
    }
    JobService.NodeOutcome execute() { return ReflectionTestUtils.invokeMethod(definition.steps().get(0).nodes().get(0), "run", 99L); }

    @Test void registersOnlyAfterIdentityCheckAndPersistsIntentBeforePublishingWithoutRestoring() throws Exception {
        var accepted = accept();
        assertThat(definition.type()).isEqualTo("etcd_import");
        verifyNoInteractions(ssh, identity);
        assertThat(execute().success()).isTrue();
        verify(identity).verify("private-info", "private-config", "private-nodes", "private-ca", context.payload());
        assertThat(registrations).isEqualTo(1);
        var record = records.get(accepted.id());
        assertThat(record.getStatus()).isEqualTo("ready");
        assertThat(record.getRevision()).isEqualTo(42L);
        assertThat(service.list(1).get(0).revision()).isEqualTo(42L);
        verify(ssh).uploadEtcdSnapshot(any(), any(), eq(99L), eq(accepted.id()));
        verify(ssh, never()).upload(any(), any(), anyString());
        assertThat(record.getOriginalCreatedAt()).isNull();
        assertThat(record.isCleanupPending()).isFalse();
        assertThat(Files.exists(storage.file(accepted.id()))).isFalse();
        verify(events, atLeastOnce()).publish(eq(99L), eq("log"), argThat(payload -> !payload.toString().contains("private-")));
        verify(ssh, never()).execute(any(), contains("KF_RESTORE_ACTION"), any());
    }

    @Test void duplicateDigestStillRequiresAnIndependentIdentityCheckAndNeverOverwritesTheOriginal() throws Exception {
        var accepted = accept();
        var record = records.get(accepted.id());
        String original = "kubefoundry-etcd-20261021T010203Z.db";
        when(backups.forNode(cluster, control)).thenReturn(List.of(new EtcdBackupService.Backup(10L, "cp-a", original,
                "2026-10-21T01:02:03Z", record.getBytes(), 42, record.getSha256(), "verified", "ok")));
        assertThat(execute().success()).isTrue();
        verify(identity).verify(anyString(), anyString(), anyString(), anyString(), eq(context.payload()));
        assertThat(registrations).isZero();
        assertThat(record.getBackupId()).isEqualTo(original);
        assertThat(record.getOriginalCreatedAt()).isEqualTo("2026-10-21T01:02:03Z");
        assertThat(record.getRevision()).isEqualTo(42L);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"", "0", "-1", "9223372036854775808", "private-invalid"})
    void invalidRevisionCannotPublishABackup(String invalid) throws Exception {
        revision = invalid;
        var accepted = accept();
        assertThat(execute().success()).isFalse();
        var record = records.get(accepted.id());
        assertThat(record.getStatus()).isEqualTo("failed");
        assertThat(record.getRevision()).isNull();
        assertThat(record.getBackupId()).isNull();
        assertThat(record.getMessage()).containsAnyOf("revision", "校验结果不完整").doesNotContain("private-invalid");
        assertThat(registrations).isZero();
        assertThat(Files.exists(storage.file(accepted.id()))).isFalse();
    }

    @Test void identityFailureLeavesNoUsableBackupAndDoesNotLeakRawValues() throws Exception {
        var accepted = accept();
        doThrow(new IllegalArgumentException("private-ca-mismatch")).when(identity).verify(anyString(), anyString(), anyString(), anyString(), any());
        assertThat(execute().success()).isFalse();
        var record = records.get(accepted.id());
        assertThat(record.getStatus()).isEqualTo("failed");
        assertThat(record.getBackupId()).isNull();
        assertThat(record.getMessage()).doesNotContain("private-");
        assertThat(registrations).isZero();
        assertThat(Files.exists(storage.file(accepted.id()))).isFalse();
    }

    @Test void cleanupFailureKeepsExplicitPendingStateAndOnlyClearsItAfterSuccessfulRetry() throws Exception {
        var accepted = accept();
        cleanupFails = true;
        assertThat(execute().success()).isTrue();
        var record = records.get(accepted.id());
        assertThat(record.getStatus()).isEqualTo("ready");
        assertThat(record.isCleanupPending()).isTrue();
        assertThat(service.retryCleanup(accepted.id())).isFalse();
        cleanupFails = false;
        assertThat(service.retryCleanup(accepted.id())).isTrue();
        assertThat(record.isCleanupPending()).isFalse();
    }

    @Test void admissionFailureRemovesLocalSnapshotWithoutCreatingAJob() throws Exception {
        when(admission.submit(eq(1L), any(LongSupplier.class))).thenThrow(new ActiveInstallerJobException("restore", 80));
        assertThatThrownBy(this::accept).isInstanceOf(ActiveInstallerJobException.class);
        verifyNoInteractions(ssh);
        assertThat(Files.list(directory.resolve("etcd-imports")).count()).isZero();
    }
}
