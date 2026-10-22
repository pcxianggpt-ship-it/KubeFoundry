package io.kubefoundry.installer;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.kubefoundry.cluster.*;
import io.kubefoundry.job.Job;
import io.kubefoundry.job.JobService;
import io.kubefoundry.ssh.SshService;
import io.kubefoundry.ssh.SshSession;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ClusterRestoreServiceTest {
    ClusterRepository clusters = mock(ClusterRepository.class);
    NodeRepository nodes = mock(NodeRepository.class);
    InstallationSnapshotService installations = mock(InstallationSnapshotService.class);
    ClusterRestoreSnapshotRepository snapshots = mock(ClusterRestoreSnapshotRepository.class);
    InstallerAdmission admission = mock(InstallerAdmission.class);
    JobService jobs = mock(JobService.class);
    EtcdBackupService backups = mock(EtcdBackupService.class);
    EtcdRestoreScripts scripts = mock(EtcdRestoreScripts.class);
    RemoteStepRunner runner = mock(RemoteStepRunner.class);
    RemoteSessionProvider sessions = mock(RemoteSessionProvider.class);
    EtcdRestoreTools tools = mock(EtcdRestoreTools.class);
    ClusterRestoreService service;
    Cluster cluster;
    Node control;
    Node worker;
    InstallationSnapshotService.LatestInstallContext context;
    String digest = "a".repeat(64);
    String backupId = "kubefoundry-etcd-20261016T010203Z.db";

    @BeforeEach
    void fixture() throws Exception {
        cluster = new Cluster("production");
        ReflectionTestUtils.setField(cluster, "id", 1L);
        ReflectionTestUtils.setField(cluster, "kubernetesVersion", "1.30.14");
        cluster.markInstallationFinished(true);
        control = node(10L, "cp-a", "10.0.0.1", "control_plane");
        worker = node(11L, "worker-a", "10.0.0.2", "worker");
        context = new InstallationSnapshotService.LatestInstallContext(
                InstallationSnapshotPayload.capture(cluster, List.of(control, worker)), 70L, "success");
        when(clusters.findById(1L)).thenReturn(Optional.of(cluster));
        when(nodes.findByClusterIdOrderById(1L)).thenReturn(List.of(control, worker));
        when(installations.latestInstallContext(1L)).thenReturn(context);
        when(backups.forNode(cluster, control)).thenReturn(List.of(new EtcdBackupService.Backup(
                10L, "cp-a", backupId, "2026-10-16T01:02:03Z", 4096, 42, digest, "verified", "verified")));
        when(admission.submit(eq(1L), any(LongSupplier.class)))
                .thenAnswer(call -> call.getArgument(1, LongSupplier.class).getAsLong());
        when(jobs.submit(any())).thenReturn(99L);
        when(jobs.get(99L)).thenReturn(new Job(cluster, "restore"));
        EtcdRestoreTools.Stage stage = mock(EtcdRestoreTools.Stage.class);
        when(stage.directory()).thenReturn("/var/lib/kubefoundry/jobs/99/etcd-restore/tools");
        when(stage.etcdutl()).thenReturn("/var/lib/kubefoundry/jobs/99/etcd-restore/tools/etcdutl");
        when(tools.job(any(), anyString(), eq(99L))).thenReturn(stage);
        when(sessions.withSession(any(), any(), any())).thenAnswer(call ->
                call.getArgument(2, RemoteSessionProvider.SessionWork.class).apply(mock(SshSession.class)));
        service = new ClusterRestoreService(clusters, nodes, installations, snapshots, admission, jobs,
                backups, scripts, runner, sessions, tools, new ObjectMapper());
    }

    @Test
    void rejectsMissingConfirmationOrArbitraryServerPathBeforeScanningRemoteBackups() {
        assertThatThrownBy(() -> service.start(1L, new ClusterRestoreService.Request(
                10L, backupId, digest, false, "RESTORE production"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.start(1L, new ClusterRestoreService.Request(
                10L, "/etc/shadow", digest, true, "RESTORE production"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.start(1L, new ClusterRestoreService.Request(
                10L, backupId, digest, true, "RESTORE other"))).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(backups, jobs);
    }

    @Test
    void rejectsChangedTopologyOrSoftwareVersionBeforeAnyDestructiveWork() {
        worker.update("worker-a", "10.0.0.3", "", "worker", "root", 22);
        assertThatThrownBy(() -> service.start(1L, request())).hasMessageContaining("原节点拓扑");
        worker.update("worker-a", "10.0.0.2", "", "worker", "root", 22);
        ReflectionTestUtils.setField(cluster, "kubernetesVersion", "1.31.0");
        assertThatThrownBy(() -> service.start(1L, request())).hasMessageContaining("软件版本");
        verifyNoInteractions(backups, jobs);
    }

    @Test void importedBackupRequiresASuccessfulCheckAgainstTheCurrentInstallationSource() throws Exception {
        var repository = mock(EtcdSnapshotImportRepository.class);
        service.imports(repository);
        var upload = new EtcdImportStorage.Upload(UUID.randomUUID().toString(), java.nio.file.Path.of("unused"), digest, 4096, "original.db");
        var imported = new EtcdSnapshotImport(upload, 1L, 90L, 69L);
        imported.ready(backupId, null);
        when(repository.findByClusterIdOrderByCreatedAtDesc(1L)).thenReturn(List.of(imported));
        assertThatThrownBy(() -> service.start(1L, request())).hasMessageContaining("当前原安装来源");
        verifyNoInteractions(backups, jobs);
        var current = new EtcdSnapshotImport(upload, 1L, 91L, 70L);
        current.registering(backupId);
        current.state("failed", "登记后断连");
        when(repository.findByClusterIdOrderByCreatedAtDesc(1L)).thenReturn(List.of(current));
        assertThatThrownBy(() -> service.start(1L, request())).hasMessageContaining("成功校验记录");
        current.ready(backupId, null);
        assertThat(service.start(1L, request())).isEqualTo(99L);
    }

    @Test
    void rejectsAnOtherwiseMatchingMultiControlSnapshot() {
        Node second = node(12L, "cp-b", "10.0.0.3", "control_plane");
        List<Node> targets = List.of(control, worker, second);
        var multiple = new InstallationSnapshotService.LatestInstallContext(
                InstallationSnapshotPayload.capture(cluster, targets), 70L, "success");
        assertThatThrownBy(() -> ClusterRestoreService.validateContext(cluster, targets, multiple))
                .hasMessageContaining("仅支持单控制节点");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/data/k8s_install", "/home/app1/k8s_install"})
    void pinsTheSelectedDigestAndPersistsAnIndependentAuditedRestoreJob(String workDirectory) throws Exception {
        cluster.updateInstallationConfiguration(workDirectory, null);
        context = new InstallationSnapshotService.LatestInstallContext(
                InstallationSnapshotPayload.capture(cluster, List.of(control, worker)), 70L, "success");
        when(installations.latestInstallContext(1L)).thenReturn(context);
        assertThat(service.start(1L, request())).isEqualTo(99L);
        ArgumentCaptor<JobService.JobDefinition> submitted = ArgumentCaptor.forClass(JobService.JobDefinition.class);
        verify(jobs).submit(submitted.capture());
        assertThat(submitted.getValue().type()).isEqualTo("restore");
        assertThat(submitted.getValue().steps()).hasSize(2).allSatisfy(step -> {
            assertThat(step.componentGroupKey()).isNull();
            assertThat(step.stageKey()).isEqualTo("etcd_restore");
            assertThat(step.failFast()).isTrue();
            assertThat(step.nodes()).extracting(JobService.NodeOperation::nodeId).containsExactly(10L);
        });
        ArgumentCaptor<ClusterRestoreSnapshot> audit = ArgumentCaptor.forClass(ClusterRestoreSnapshot.class);
        verify(snapshots).saveAndFlush(audit.capture());
        assertThat(audit.getValue().getSourceInstallJobId()).isEqualTo(70L);
        assertThat(audit.getValue().getSnapshotJson()).contains(digest, backupId, "production", "kubernetesVersion")
                .doesNotContain("ciphertext", "private_key");
        when(scripts.command(anyMap())).thenReturn("managed command");
        when(runner.runCommandCapture(eq(99L), eq(cluster), eq(control), eq("etcd-restore-preflight"), any(), any()))
                .thenReturn(new RemoteStepRunner.CommandOutcome(0, "", "", "logs/preflight.log"));
        JobService.NodeOutcome outcome = ReflectionTestUtils.invokeMethod(
                submitted.getValue().steps().get(0).nodes().get(0), "run", 99L);
        assertThat(outcome.success()).isTrue();
        ArgumentCaptor<Map<String, String>> environment = ArgumentCaptor.forClass(Map.class);
        verify(scripts).command(environment.capture());
        assertThat(environment.getValue()).containsEntry("KF_RESTORE_SHA256", digest)
                .containsEntry("KF_RESTORE_NODE_NAMES", "cp-a,worker-a")
                .containsEntry("KF_RESTORE_K8S_VERSION", context.payload().kubernetesVersion())
                .containsEntry("KF_RESTORE_WORK_DIR", context.payload().kubernetesWorkDir())
                .doesNotContainKey("KF_SSH_LOGIN_UID")
                .doesNotContainKey("KF_SYSTEM_ROOT");
    }

    @Test
    void changedOrInvalidSelectedDigestNeverCreatesAJob() throws Exception {
        when(backups.forNode(cluster, control)).thenReturn(List.of());
        assertThatThrownBy(() -> service.start(1L, request())).hasMessageContaining("不存在、已变化");
        verifyNoInteractions(admission, jobs, snapshots);
    }

    @Test
    void resetClusterCannotUseAHistoricalSuccessfulInstallationSnapshot() {
        cluster.resetInstallation();
        assertThatThrownBy(() -> service.start(1L, request())).hasMessageContaining("已重置或未安装");
        verifyNoInteractions(backups, admission, jobs, snapshots);
    }

    @Test
    void rechecksTheInstallSourceInsideTheAdmissionLock() {
        when(installations.latestInstallContext(1L)).thenReturn(context,
                new InstallationSnapshotService.LatestInstallContext(context.payload(), 71L, "success"));
        assertThatThrownBy(() -> service.start(1L, request())).hasMessageContaining("安装快照或节点发生变化");
        verifyNoInteractions(jobs, snapshots);
    }

    @Test
    void neverDistributesToolsOrExecutesAfterAQueuedInstallSourceChanges() {
        service.start(1L, request());
        ArgumentCaptor<JobService.JobDefinition> submitted = ArgumentCaptor.forClass(JobService.JobDefinition.class);
        verify(jobs).submit(submitted.capture());
        when(installations.latestInstallContext(1L)).thenReturn(
                new InstallationSnapshotService.LatestInstallContext(context.payload(), 71L, "success"));
        JobService.NodeOutcome outcome = ReflectionTestUtils.invokeMethod(
                submitted.getValue().steps().get(0).nodes().get(0), "run", 99L);
        assertThat(outcome.success()).isFalse();
        assertThat(outcome.message()).contains("安装来源或节点发生变化");
        verifyNoInteractions(tools, sessions, runner);
    }

    @Test
    void auditDoesNotCopyArbitraryRuntimeSecretsOrAuthenticationFingerprints() {
        var payload = context.payload().withRuntimeSettings(Map.of(10L,
                new InstallationSnapshotPayload.RuntimeConfiguration(Map.of(),
                        Map.of("private_runtime_option", "sensitive-runtime-value"),
                        Map.of("private_option", "sensitive-advanced-value"))));
        context = new InstallationSnapshotService.LatestInstallContext(payload, 70L, "success");
        when(installations.latestInstallContext(1L)).thenReturn(context);
        service.start(1L, request());
        ArgumentCaptor<ClusterRestoreSnapshot> audit = ArgumentCaptor.forClass(ClusterRestoreSnapshot.class);
        verify(snapshots).saveAndFlush(audit.capture());
        assertThat(audit.getValue().getSnapshotJson()).contains(digest, backupId, "cp-a", "worker-a")
                .doesNotContain("sensitive-runtime-value", "sensitive-advanced-value", "authenticationFingerprint",
                        "runtimeSettings", "private_runtime_option");
    }

    @Test
    void distinguishesManualInterventionAfterApiExposureFromPreflightFailure() {
        service.start(1L, request());
        ArgumentCaptor<JobService.JobDefinition> submitted = ArgumentCaptor.forClass(JobService.JobDefinition.class);
        verify(jobs).submit(submitted.capture());
        when(scripts.command(anyMap())).thenReturn("managed command");
        when(runner.runCommandCapture(eq(99L), eq(cluster), eq(control), eq("etcd-restore-restore"), any(), any()))
                .thenReturn(new RemoteStepRunner.CommandOutcome(1, "", "API 已开放后发生失败", "logs/restore.log"));
        JobService.NodeOutcome outcome = ReflectionTestUtils.invokeMethod(
                submitted.getValue().steps().get(1).nodes().get(0), "run", 99L);
        assertThat(outcome.success()).isFalse();
        assertThat(outcome.message()).contains("需人工处理", "禁止自动启用旧数据", "/var/backups/kubefoundry/restore/job-99");
    }

    private ClusterRestoreService.Request request() {
        return new ClusterRestoreService.Request(10L, backupId, digest, true, "RESTORE production");
    }
    private Node node(long id, String hostname, String ip, String role) {
        Node node = new Node(cluster);
        ReflectionTestUtils.setField(node, "id", id);
        node.update(hostname, ip, "", role, "root", 22);
        node.replaceRoles(Set.of(role));
        node.completeNodeTest("kylin", "V10", "amd64");
        return node;
    }
}
