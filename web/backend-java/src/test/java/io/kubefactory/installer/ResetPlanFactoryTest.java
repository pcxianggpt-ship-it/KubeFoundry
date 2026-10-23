package io.kubefactory.installer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ResetPlanFactoryTest {

    @Test
    void acceptsOnlyNonSensitiveAbsoluteWorkDirectories() {
        assertThat(ResetPlanFactory.requireSafeWorkDir("/data/kubernetes"))
                .isEqualTo("/data/kubernetes");
    }

    @Test
    void rejectsDangerousOrRelativeWorkDirectories() {
        for (String unsafe : new String[] {"", "/", "/etc/kubernetes", "/var/lib/kubernetes",
                "/root/kubernetes", "relative/path", "/data/../etc/kubernetes", "/data/ok\nvalue"}) {
            assertThatThrownBy(() -> ResetPlanFactory.requireSafeWorkDir(unsafe))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Kubernetes 工作目录不安全，拒绝执行远程重置");
        }
    }

    @Test
    void resetScriptsKeepRegistryCleanupAndVerificationBehindExplicitGuards() throws Exception {
        Path root = InstallPlanFactory.discoverProjectRoot(Path.of(""));
        String cleanup = Files.readString(root.resolve("scripts/steps/reset/reset-kubernetes-node.sh"));
        String verification = Files.readString(
                root.resolve("scripts/verify/reset/verify-reset-kubernetes-node.sh"));

        assertThat(cleanup)
                .contains("cleanup_registry", "remove_system_directory", "has_role registry",
                        "unmount_managed_mounts", "findmnt -rn -o TARGET", "umount -l",
                        "systemctl stop containerd || fail", "cleanup_managed_nfs",
                        "remove_managed_block", "# >>>KubeFactory NFS fstab>>>",
                        "# >>>KubeFactory NFS exports>>>", "remove_system_directory /run/flannel",
                        "ip link delete cni0", "ip link delete flannel.1")
                .doesNotContain("rm -rf --one-file-system -- /etc/kubernetes");
        assertThat(Files.readString(root.resolve("scripts/steps/reset/reset-kubemate-components.sh")))
                .contains("helm get metadata", "KF_RESET_HELM_RELEASE_CHECKSUMS",
                        "app.kubernetes.io/managed-by", "for brand in kubefactory kubefoundry",
                        "\\.io/media-sha256", "expected_label");
        assertThat(cleanup.lastIndexOf("cleanup_registry"))
                .isLessThan(cleanup.indexOf("systemctl stop containerd || fail"));
        assertThat(cleanup.indexOf("systemctl stop containerd || fail"))
                .isLessThan(cleanup.indexOf("remove_managed_directory \"${KF_CONTAINERD_ROOT:-}\""));
        assertThat(verification)
                .contains("verify_registry", "assert_absent /etc/kubernetes",
                        "assert_absent /run/flannel", "Kubernetes CNI 网络接口残留未清理",
                        "kubelet 服务仍在运行");
    }

    @Test
    void buildsCleanupGroupsFromSnapshotAndNonTerminalComponentStates() {
        InstallationSnapshotPayload payload = new InstallationSnapshotPayload(1L, "cluster", "v1", "/data/k8s",
                "local", List.of(), 1L, List.of(
                        new InstallationSnapshotPayload.ComponentGroup("nfs", true, java.util.Map.of()),
                        new InstallationSnapshotPayload.ComponentGroup("traefik", false, java.util.Map.of())),
                "v0.3.0", java.util.Map.of());
        io.kubefactory.cluster.Cluster cluster = new io.kubefactory.cluster.Cluster("cluster");
        io.kubefactory.cluster.ClusterComponentState state =
                new io.kubefactory.cluster.ClusterComponentState(cluster, "traefik");
        state.markFailed("INSTALL_FAILED", 1L);
        io.kubefactory.job.Job job = new io.kubefactory.job.Job(cluster, "install");
        io.kubefactory.job.JobStep nfsStep = new io.kubefactory.job.JobStep(
                job, "NFS", 1, "nfs", "32-install-nfs", "nfs", "NFS", 1, 1);
        nfsStep.markSuccess();

        assertThat(ResetPlanFactory.componentGroups(payload, List.of(state), List.of(nfsStep)))
                .containsExactlyInAnyOrder("nfs", "traefik");
    }

    @Test
    void doesNotCleanupEnabledSnapshotGroupWithoutExecutionOrStateEvidence() {
        InstallationSnapshotPayload payload = new InstallationSnapshotPayload(1L, "cluster", "v1", "/data/k8s",
                "local", List.of(), 1L, List.of(
                        new InstallationSnapshotPayload.ComponentGroup("nfs", true, java.util.Map.of())),
                "v0.3.0", java.util.Map.of());

        assertThat(ResetPlanFactory.componentGroups(payload, List.of(), List.of())).isEmpty();
    }

    @Test
    void exposesOnlySnapshotCheckedHelmMediaForReset() {
        InstallationSnapshotPayload payload = new InstallationSnapshotPayload(1L, "cluster", "v1", "/data/k8s",
                "local", List.of(), 1L, List.of(), "v0.3.0", java.util.Map.of(
                        "kube-media/03.setup_file/v1/helmapp/alloy", "a".repeat(64),
                        "kube-media/03.setup_file/v1/helmapp/loki", "b".repeat(64)));

        RuntimeSettings settings = new ResetPlanFactory(".").runtimeSettings(payload,
                java.util.Set.of("storage_observability"));

        assertThat(settings.envValue("reset_helm_release_checksums"))
                .isEqualTo("alloy=" + "a".repeat(64) + ",loki=" + "b".repeat(64));
    }

    @Test
    void exposesRedisMediaChecksumOnlyForAnInstalledRedisGroup() {
        InstallationSnapshotPayload payload = new InstallationSnapshotPayload(1L, "cluster", "v1", "/data/k8s",
                "local", List.of(), 1L, List.of(), "v0.3.2", java.util.Map.of(
                        "kube-media/03.setup_file/v1/helmapp/redis", "c".repeat(64)));

        RuntimeSettings settings = new ResetPlanFactory(".").runtimeSettings(payload,
                java.util.Set.of("redis_sentinel"));

        assertThat(settings.envValue("reset_helm_release_checksums"))
                .isEqualTo("redis=" + "c".repeat(64) + ",kubefactory-redis=" + "c".repeat(64)
                        + ",kubefoundry-redis=" + "c".repeat(64));
    }

    @Test
    void recordsSharedOpenEbsEvenWhenNoConsumerHasCompleted() {
        InstallationSnapshotPayload payload = new InstallationSnapshotPayload(1L, "cluster", "v1", "/data/k8s",
                "local", List.of(), 1L, List.of(), "v0.3.2", java.util.Map.of(
                        "kube-media/03.setup_file/v1/helmapp/openebs", "d".repeat(64)));
        io.kubefactory.cluster.Cluster cluster = new io.kubefactory.cluster.Cluster("cluster");
        io.kubefactory.job.JobStep step = new io.kubefactory.job.JobStep(
                new io.kubefactory.job.Job(cluster, "install"), "OpenEBS", 1, null,
                "47-install-openebs", "component_prerequisite", "Kubemate 公共准备", 5, 2);
        assertThat(ResetPlanFactory.componentGroups(payload, List.of(), List.of(step))).isEmpty();
        step.markSkipped("JOB_ABORTED");
        assertThat(ResetPlanFactory.componentGroups(payload, List.of(), List.of(step))).isEmpty();
        step.markRunning();
        assertThat(ResetPlanFactory.componentGroups(payload, List.of(), List.of(step))).containsExactly("openebs");
        step.markFailed();
        assertThat(ResetPlanFactory.componentGroups(payload, List.of(), List.of(step))).containsExactly("openebs");
        step.markSuccess();
        java.util.Set<String> groups = ResetPlanFactory.componentGroups(payload, List.of(), List.of(step));
        assertThat(groups).containsExactly("openebs");
        assertThat(new ResetPlanFactory(".").runtimeSettings(payload, groups)
                .envValue("reset_helm_release_checksums")).isEqualTo("openebs=" + "d".repeat(64));
        assertThat(new ResetPlanFactory(".").runtimeSettings(payload, java.util.Set.of("redis_sentinel"))
                .envValue("reset_helm_release_checksums")).isEqualTo("openebs=" + "d".repeat(64));
    }
}
