package io.kubefactory.installer;

import io.kubefactory.cluster.Cluster;
import io.kubefactory.cluster.Node;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ComponentMediaServiceTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void selectsOnlyThePrimaryControlPlaneArchitectureAndCapturesChecksums() throws Exception {
        Files.createDirectories(temporaryDirectory.resolve("kube-media/02.container_runtime"));
        Files.writeString(temporaryDirectory.resolve("kube-media/02.container_runtime/helm-v4.0.0-linux-amd64.tar.gz"), "amd64", StandardCharsets.UTF_8);
        Files.writeString(temporaryDirectory.resolve("kube-media/02.container_runtime/helm-v4.0.0-linux-arm64.tar.gz"), "arm64", StandardCharsets.UTF_8);
        ComponentMediaService media = new ComponentMediaService(temporaryDirectory);

        InstallStep.Resource resource = media.helmResource(snapshot("arm64"));
        InstallStep step = new InstallStep("29-install-helm", "Helm", "component", "primary_control_plane",
                temporaryDirectory.resolve("script.sh"), null, "serial", 1, true, List.of(resource),
                List.of(), List.of(), "", null);
        InstallPlan verified = media.verifyAndChecksum(new InstallPlan(List.of(step)));
        InstallStep.Resource checked = verified.require("29-install-helm").resources().get(0);

        assertThat(checked.localPath().toString().replace('\\', '/')).endsWith("kube-media/02.container_runtime/helm-v4.0.0-linux-arm64.tar.gz");
        assertThat(checked.remotePath()).isEqualTo("/tmp/kubefactory/jobs/{job_id}/resources/shared/helm-v4.0.0-linux-arm64.tar.gz");
        assertThat(checked.checksum()).hasSize(64);
        assertThat(media.checksums(verified)).containsKey("kube-media/02.container_runtime/helm-v4.0.0-linux-arm64.tar.gz");
    }

    @Test
    void resolvesAmd64ArchiveFromRuntimeMediaWithoutFallingBackToRootTools() throws Exception {
        Files.createDirectories(temporaryDirectory.resolve("tools"));
        Files.writeString(temporaryDirectory.resolve("tools/helm-amd"), "legacy binary");
        ComponentMediaService media = new ComponentMediaService(temporaryDirectory);
        InstallStep.Resource resource = media.helmResource(snapshot("amd64"));
        assertThat(resource.localPath()).isEqualTo(temporaryDirectory.resolve(
                "kube-media/02.container_runtime/helm-v4.0.0-linux-amd64.tar.gz"));
        InstallStep step = InstallStep.componentScript("29-install-helm", "Helm", "primary_control_plane",
                temporaryDirectory.resolve("install.sh"), null, "serial", 1, true, "").withResources(List.of(resource));
        assertThatThrownBy(() -> media.verifyAndChecksum(new InstallPlan(List.of(step))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("missing");
    }

    @Test
    void rejectsMissingMediaBeforeJobSubmission() throws Exception {
        ComponentMediaService media = new ComponentMediaService(temporaryDirectory);
        InstallStep.Resource missing = InstallStep.Resource.local(temporaryDirectory.resolve("missing"), "file",
                "/tmp/kubefactory/jobs/{job_id}/resources/shared/missing");
        InstallStep step = new InstallStep("resource", "Resource", "component", "primary_control_plane",
                temporaryDirectory.resolve("script.sh"), null, "serial", 1, true, List.of(missing),
                List.of(), List.of(), "", null);

        assertThatThrownBy(() -> media.verifyAndChecksum(new InstallPlan(List.of(step))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("missing");
    }

    @Test
    void resumeBindsSnapshotChecksumWithoutReadingMediaBeforePreverification() {
        ComponentMediaService media = new ComponentMediaService(temporaryDirectory);
        InstallStep.Resource missing = InstallStep.Resource.local(temporaryDirectory.resolve("missing"), "file",
                "/tmp/kubefactory/jobs/{job_id}/resources/shared/missing");
        InstallStep step = new InstallStep("resource", "Resource", "component", "primary_control_plane",
                temporaryDirectory.resolve("script.sh"), null, "serial", 1, true, List.of(missing),
                List.of(), List.of(), "", null);
        InstallationSnapshotPayload base = snapshot("amd64");
        InstallationSnapshotPayload source = new InstallationSnapshotPayload(
                base.clusterId(), base.clusterName(), base.kubernetesVersion(), base.kubernetesWorkDir(),
                base.imageRegistryType(), base.nodes(), base.componentConfigurationVersion(),
                base.componentGroups(), InstallationSnapshotPayload.COMPONENT_PLAN_VERSION,
                Map.of("missing", "a".repeat(64)));

        InstallPlan resumed = media.applySnapshotChecksums(new InstallPlan(List.of(step)), source);

        assertThat(resumed.require("resource").resources().get(0).checksum())
                .isEqualTo("a".repeat(64));
        assertThat(temporaryDirectory.resolve("missing")).doesNotExist();

        assertThatThrownBy(() -> media.applySnapshotChecksums(
                new InstallPlan(List.of(step)), base))
                .isInstanceOf(InstallResumeException.class)
                .hasMessageContaining("校验信息");
    }

    @Test
    void assignsEveryComponentStepAnIndependentPermanentRemoteResourceDirectory() throws Exception {
        Path minio = temporaryDirectory.resolve(
                "kube-media/03.setup_file/v1.29.3/minio");
        Files.createDirectories(minio);
        Files.writeString(minio.resolve("tenant.yaml"), "kind: Tenant\n", StandardCharsets.UTF_8);
        ComponentMediaService media = new ComponentMediaService(temporaryDirectory);

        InstallStep.Resource resource = media.componentResource(
                snapshot("amd64"), "storage_observability", "49-install-minio");

        assertThat(resource.remotePath()).isEqualTo(
                "/tmp/kubefactory/jobs/{job_id}/resources/storage_observability/49-install-minio");
    }

    @Test
    void mapsRedisSentinelToTheFrozenRedisDirectory() {
        ComponentMediaService media = new ComponentMediaService(temporaryDirectory);

        InstallStep.Resource resource = media.componentResource(
                snapshot("amd64"), "redis_sentinel", "43-install-redis-sentinel");

        assertThat(resource.localPath().toString().replace('\\', '/'))
                .endsWith("kube-media/03.setup_file/vunknown/helmapp/redis");
        assertThat(resource.remotePath()).endsWith(
                "/resources/redis_sentinel/43-install-redis-sentinel");
    }

    @Test
    void resolvesOpenEbsAsSharedMediaWithoutAConsumerGroup() {
        ComponentMediaService media = new ComponentMediaService(temporaryDirectory);
        InstallStep.Resource resource = media.componentResource(snapshot("amd64"), null, "47-install-openebs");
        assertThat(resource.localPath().toString().replace('\\', '/'))
                .endsWith("kube-media/03.setup_file/vunknown/helmapp/openebs");
        assertThat(resource.remotePath()).endsWith("/resources/shared/47-install-openebs");
    }

    private static InstallationSnapshotPayload snapshot(String architecture) {
        Cluster cluster = new Cluster("component-media");
        ReflectionTestUtils.setField(cluster, "id", 1L);
        cluster.updateInstallationConfiguration("/data/kubernetes", "REGISTRY");
        cluster.updateKubemateEnabled(true);
        Node node = new Node(cluster);
        ReflectionTestUtils.setField(node, "id", 2L);
        node.update("cp-1", "10.0.0.1", "", "control_plane", "root", 22);
        node.completeNodeTest("kylin", "V10", architecture);
        return InstallationSnapshotPayload.capture(cluster, List.of(node), List.of(), Map.of());
    }
}
