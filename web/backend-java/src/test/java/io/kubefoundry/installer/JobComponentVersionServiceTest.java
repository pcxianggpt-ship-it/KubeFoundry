package io.kubefoundry.installer;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.kubefoundry.cluster.*;
import io.kubefoundry.job.*;
import io.kubefoundry.ssh.SshService;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class JobComponentVersionServiceTest {
    ObjectMapper mapper = new ObjectMapper();
    JobComponentVersionRepository reports = mock(JobComponentVersionRepository.class);
    JobRepository jobs = mock(JobRepository.class);
    JobComponentVersionService service = new JobComponentVersionService(reports, mock(InstallConfirmationRepository.class),
            mock(InstallationSnapshotService.class), mock(NodeRepository.class), jobs, mock(ClusterRepository.class),
            mock(RemoteSessionProvider.class), mock(SshService.class), mapper);

    @Test void reportsActualImageDigestsAndChartDifferencesWithoutUsingPlannedAsActual() throws Exception {
        var app = new PlannedComponentVersions.Version("app", "kubemate", "kubemate", "1.30.2.7", "image",
                "registry:5000/amarsoft/kubemate:1.30.2.7", "app.yaml");
        var missing = new PlannedComponentVersions.Version("log", "kubemate", "log-download", "1.1.0", "image",
                "registry:5000/amarsoft/log-download:1.1.0", "publish.yaml");
        var helm = new PlannedComponentVersions.Version("helm", "redis_sentinel", "redis", "8.2.1", "helm", "redis-28.0.12", "Chart.yaml");
        String output = """
                __KF_POD__kubemate-system|app-pod|app|10.2.10.192:5000/amarsoft/kubemate:1.30.2.8|sha256:actual-image
                __KF_POD__unrelated|other-pod|other|10.2.10.192:5000/amarsoft/log-download:1.1.0|sha256:other-image
                __KF_HELM__[{"namespace":"redis-sentinel","name":"redis","chart":"redis-28.0.13","app_version":"8.2.1"}]
                """;
        var rows = service.workloads(List.of(app, missing, helm), output);
        assertThat(rows).hasSize(3);
        assertThat(rows.get(0).actual()).isEqualTo("1.30.2.8");
        assertThat(rows.get(0).reference()).isEqualTo("sha256:actual-image");
        assertThat(rows.get(0).status()).isEqualTo("mismatch");
        assertThat(rows.get(1).actual()).isEmpty();
        assertThat(rows.get(1).status()).isEqualTo("unverified");
        assertThat(rows.get(2).status()).isEqualTo("mismatch");
    }

    @Test void historicalReadDoesNotProbeTheCurrentClusterOrInventAReport() {
        when(jobs.findById(70L)).thenReturn(Optional.of(new Job(new Cluster("fixture"), "install")));
        when(reports.findById(70L)).thenReturn(Optional.empty());
        assertThat(service.report(70).available()).isFalse();
        assertThat(service.report(70).items()).isEmpty();
    }

    @Test void malformedHelmOutputKeepsPodEvidenceAndDigestOnlyImagesRemainUnverified() throws Exception {
        var image = new PlannedComponentVersions.Version("app", "kubemate", "kubemate", "1.30.2.7", "image",
                "registry:5000/amarsoft/kubemate:1.30.2.7", "app.yaml");
        var unknown = new PlannedComponentVersions.Version("unknown", "kubemate", "kubemate", "未知", "image",
                "registry:5000/amarsoft/kubemate:latest", "app.yaml");
        var helm = new PlannedComponentVersions.Version("helm", "redis_sentinel", "redis", "8.2.1", "helm", "redis-28.0.12", "Chart.yaml");
        String pod = "__KF_POD__kubemate-system|app|app|registry:5000/amarsoft/kubemate@sha256:actual-image|sha256:actual-image\n";
        for (String malformed : List.of("broken-json", "null", "{}")) {
            var rows = service.workloads(List.of(image, unknown, helm), pod + "__KF_HELM__" + malformed);
            assertThat(rows).hasSize(3);
            assertThat(rows.get(0).actual()).isEqualTo("sha256:actual-image");
            assertThat(rows.get(0).status()).isEqualTo("unverified");
            assertThat(rows.get(1).status()).isEqualTo("unverified");
            assertThat(rows.get(2).actual()).isEmpty();
        }
        var rows = service.workloads(List.of(helm), "__KF_HELM__[{\"namespace\":\"redis-sentinel\",\"name\":\"redis\",\"chart\":\"redis-sentinel-28.0.12\",\"app_version\":\"8.2.1\"}]");
        assertThat(rows.get(0).status()).isEqualTo("unverified");
        assertThat(rows.get(0).actual()).isEmpty();
    }

    @Test void savesPerNodeActualVersionsAndLeavesConnectionFailuresUnverified() throws Exception {
        var confirmations = mock(InstallConfirmationRepository.class);
        var snapshots = mock(InstallationSnapshotService.class);
        var nodes = mock(NodeRepository.class);
        var clusters = mock(ClusterRepository.class);
        var sessions = mock(RemoteSessionProvider.class);
        var ssh = mock(SshService.class);
        var collector = new JobComponentVersionService(reports, confirmations, snapshots, nodes, jobs, clusters, sessions, ssh, mapper);
        Cluster cluster = new Cluster("versions");
        org.springframework.test.util.ReflectionTestUtils.setField(cluster, "id", 1L);
        org.springframework.test.util.ReflectionTestUtils.setField(cluster, "kubernetesVersion", "1.30.14");
        Node control = new Node(cluster), worker = new Node(cluster);
        org.springframework.test.util.ReflectionTestUtils.setField(control, "id", 10L);
        org.springframework.test.util.ReflectionTestUtils.setField(worker, "id", 11L);
        control.update("cp-a", "10.0.0.1", "", "control_plane", "root", 22);
        worker.update("worker-a", "10.0.0.2", "", "worker", "root", 22);
        Job job = new Job(cluster, "install");
        org.springframework.test.util.ReflectionTestUtils.setField(job, "id", 99L);
        var expected = List.of(new PlannedComponentVersions.Version("kubernetes", "kubernetes", "Kubernetes", "1.30.14", "binary", "kubelet", "config"),
                new PlannedComponentVersions.Version("containerd", "containerd", "containerd", "1.7.18", "binary", "containerd", "media"));
        var confirmation = new InstallConfirmation(1L, 80L, "a".repeat(64), mapper.writeValueAsString(expected));
        when(confirmations.findByJobId(99L)).thenReturn(Optional.of(confirmation));
        when(snapshots.payloadForJob(99L)).thenReturn(InstallationSnapshotPayload.capture(cluster, List.of(control, worker)));
        when(clusters.findById(1L)).thenReturn(Optional.of(cluster));
        when(nodes.findByClusterIdOrderById(1L)).thenReturn(List.of(control, worker));
        when(sessions.withSession(eq(cluster), eq(control), org.mockito.ArgumentMatchers.any())).thenAnswer(call ->
                call.getArgument(2, RemoteSessionProvider.SessionWork.class).apply(mock(io.kubefoundry.ssh.SshSession.class)));
        when(ssh.execute(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new io.kubefoundry.ssh.SshCommandResult(0, "__KF_KUBE__Kubernetes v1.30.14\n__KF_RUNTIME__containerd github.com/containerd/containerd v1.7.19\n", ""));
        when(sessions.withSession(eq(cluster), eq(worker), org.mockito.ArgumentMatchers.any())).thenThrow(new java.io.IOException("private-ssh-detail"));
        collector.collect(job);
        var capture = org.mockito.ArgumentCaptor.forClass(JobComponentVersions.class);
        verify(reports).saveAndFlush(capture.capture());
        var rows = mapper.readTree(capture.getValue().getRowsJson());
        assertThat(rows.size()).isEqualTo(4);
        assertThat(rows.get(0).path("actual").asText()).isEqualTo("1.30.14");
        assertThat(rows.get(1).path("status").asText()).isEqualTo("mismatch");
        assertThat(rows.get(2).path("actual").asText()).isEmpty();
        assertThat(rows.get(2).path("status").asText()).isEqualTo("unverified");
        assertThat(capture.getValue().getRowsJson()).doesNotContain("private-ssh-detail");

        // 续跑沿用原计划，但实际值必须来自本次重新检测，不能复制父任务报告。
        JobComponentVersions originalReport = capture.getValue();
        Job resumed = new Job(cluster, "install", job, "resume");
        org.springframework.test.util.ReflectionTestUtils.setField(resumed, "id", 100L);
        when(reports.findById(99L)).thenReturn(Optional.of(originalReport));
        var resumedSnapshot = snapshots.payloadForJob(99L);
        when(snapshots.payloadForJob(100L)).thenReturn(resumedSnapshot);
        when(ssh.execute(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new io.kubefoundry.ssh.SshCommandResult(0, "__KF_KUBE__Kubernetes v1.30.14\n__KF_RUNTIME__containerd github.com/containerd/containerd v1.7.20\n", ""));
        collector.collect(resumed);
        verify(reports, times(2)).saveAndFlush(capture.capture());
        assertThat(capture.getValue().getPlannedJson()).isEqualTo(originalReport.getPlannedJson());
        assertThat(mapper.readTree(capture.getValue().getRowsJson()).get(1).path("actual").asText()).isEqualTo("1.7.20");
    }
}
