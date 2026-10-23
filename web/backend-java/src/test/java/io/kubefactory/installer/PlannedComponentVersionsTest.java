package io.kubefactory.installer;

import io.kubefactory.cluster.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.*;

class PlannedComponentVersionsTest {
    @TempDir Path root;

    @Test
    void readsActualRuntimeAndSelectedManifestVersionsWithoutExposingOtherYamlFields() throws Exception {
        Cluster cluster = new Cluster("versions");
        ReflectionTestUtils.setField(cluster, "id", 1L);
        Node node = new Node(cluster);
        ReflectionTestUtils.setField(node, "id", 1L);
        node.update("cp", "10.0.0.1", "", "control_plane", "root", 22);
        Files.writeString(root.resolve("containerd-1.7.18-linux-amd64.tar.gz"), "fixture");
        Path manifests = Files.createDirectory(root.resolve("kubemate"));
        Files.writeString(manifests.resolve("app.yaml"), """
                apiVersion: apps/v1
                spec:
                  containers:
                  - image: registry:5000/amarsoft/kubemate:1.30.2.7
                  - image: registry:5000/amarsoft/kubemate-log-download:1.1.0
                password: sensitive-not-a-version
                """);
        var payload = InstallationSnapshotPayload.capture(cluster, List.of(node)).withRuntimeSettings(Map.of(1L,
                new InstallationSnapshotPayload.RuntimeConfiguration(Map.of("container_runtime", root.toString()), Map.of(), Map.of())));
        Path installer = root.resolve("runtime.sh");
        Files.writeString(installer, "tar Cxzvf /usr/local containerd-1.7.18-linux-${ARCH}.tar.gz\n");
        var runtime = InstallStep.script("16-install-containerd", "containerd", "base", "all_nodes", installer, "serial", 1, true, List.of(), List.of(), List.of(), "");
        var kubemate = InstallStep.componentScript("31-install-kubemate-ui", "Kubemate", "primary_control_plane",
                root.resolve("script.sh"), "kubemate", "serial", 1, true, "")
                .withResources(List.of(InstallStep.Resource.local(manifests, "directory", "/resources")));
        var actual = new PlannedComponentVersions().resolve(payload, new InstallPlan(List.of(runtime, kubemate)));
        assertThat(actual).extracting(PlannedComponentVersions.Version::version)
                .contains("1.7.18", "1.30.2.7", "1.1.0");
        assertThat(actual.toString()).doesNotContain("sensitive-not-a-version", "Redis");
        Files.writeString(root.resolve("containerd-1.7.19-linux-amd64.tar.gz"), "another version");
        assertThat(new PlannedComponentVersions().resolve(payload, new InstallPlan(List.of(runtime))))
                .extracting(PlannedComponentVersions.Version::version).contains("1.7.18").doesNotContain("1.7.19");
        Files.delete(root.resolve("containerd-1.7.18-linux-amd64.tar.gz"));
        assertThatThrownBy(() -> new PlannedComponentVersions().resolve(payload, new InstallPlan(List.of(runtime))))
                .hasMessageContaining("安装脚本实际使用");
    }
}
