package io.kubefactory.installer;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.kubefactory.cluster.*;
import io.kubefactory.job.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class InstallPreviewServiceTest {
    @Test void failedOrChangedPrecheckCannotUseAnOlderSuccessfulResult() {
        JobRepository jobs = mock(JobRepository.class);
        PrecheckContextRepository prechecks = mock(PrecheckContextRepository.class);
        var service = new InstallPreviewService(null, null, null, null, null, null, prechecks, jobs, new ObjectMapper());
        Job latest = new Job(new Cluster("fixture"), "precheck");
        ReflectionTestUtils.setField(latest, "id", 7L);
        latest.markSuccess();
        when(jobs.findFirstByClusterIdAndTypeOrderByIdDesc(1, "precheck")).thenReturn(Optional.of(latest));
        when(prechecks.findById(7L)).thenReturn(Optional.of(new PrecheckContext(7, "old")));
        assertThatThrownBy(() -> service.requirePrecheck(1, "new")).hasMessageContaining("配置/介质已变化");
        when(prechecks.findById(7L)).thenReturn(Optional.of(new PrecheckContext(7, "new")));
        assertThat(service.requirePrecheck(1, "new").getId()).isEqualTo(7);
        latest.markFailed();
        assertThatThrownBy(() -> service.requirePrecheck(1, "new")).hasMessageContaining("预检查未通过");
    }

    @Test void fingerprintChangesWithConfigurationAndRejectsDifferentAcceptedMedia() {
        ComponentMediaService media = mock(ComponentMediaService.class);
        var service = new InstallPreviewService(null, null, null, null, media, null, null, null, new ObjectMapper());
        Cluster cluster = new Cluster("fixture");
        ReflectionTestUtils.setField(cluster, "id", 1L);
        Node node = new Node(cluster);
        ReflectionTestUtils.setField(node, "id", 1L);
        node.update("cp", "10.0.0.1", "", "control_plane", "root", 22);
        var payload = InstallationSnapshotPayload.capture(cluster, List.of(node));
        InstallPlan plan = new InstallPlan(List.of());
        when(media.checksums(plan)).thenReturn(Map.of("component", "a".repeat(64)));
        String first = service.fingerprint(payload, plan);
        assertThat(service.fingerprint(payload.withSelectedSteps(List.of("16-install-containerd")), plan)).isEqualTo(first);
        cluster.updateInstallationConfiguration("/home/app1/k8s_install", null);
        assertThat(service.fingerprint(InstallationSnapshotPayload.capture(cluster, List.of(node)), plan)).isNotEqualTo(first);
        var otherMedia = new InstallationSnapshotPayload(payload.clusterId(), payload.clusterName(), payload.kubernetesVersion(),
                payload.kubernetesWorkDir(), payload.imageRegistryType(), payload.nodes(), payload.componentConfigurationVersion(),
                payload.componentGroups(), payload.componentPlanVersion(), Map.of("component", "b".repeat(64)),
                payload.clusterConfiguration(), payload.runtimeSettings(), payload.selectedSteps());
        assertThatThrownBy(() -> service.fingerprint(otherMedia, plan)).hasMessageContaining("介质与确认内容不一致");
    }
}
