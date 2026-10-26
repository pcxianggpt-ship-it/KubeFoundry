package io.kubefactory.installer;

import io.kubefactory.cluster.Cluster;
import io.kubefactory.cluster.Node;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

class ComponentPlanFactoryTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void generatesOnlyEnabledGroupsAfterTheSharedPrerequisites() {
        ComponentPlanFactory factory = new ComponentPlanFactory(temporaryDirectory);

        InstallPlan plan = factory.create(snapshot(List.of(
                group("traefik", true), group("prometheus", false))));

        assertThat(plan.steps()).extracting(InstallStep::key).containsExactly(
                "29-install-helm", "30-create-namespace", "36-install-traefik");
        assertThat(plan.require("36-install-traefik").componentGroupKey()).isEqualTo("traefik");
        assertThat(plan.require("29-install-helm").componentGroupKey()).isNull();
        assertThat(plan.steps()).allSatisfy(step -> {
            assertThat(step.type()).isEqualTo(InstallStep.StepType.INSTALL);
            assertThat(step.verifyScript()).isEqualTo(temporaryDirectory.resolve(
                    "scripts/verify/" + ("29-install-helm".equals(step.key()) ? "phase2_k8s_base" : "phase3_ecosystem")
                            + "/verify-" + step.key() + ".sh").toAbsolutePath());
        });
        assertThat(plan.require("29-install-helm").script()).isEqualTo(temporaryDirectory.resolve(
                "scripts/steps/phase2_k8s_base/29-install-helm.sh").toAbsolutePath());
    }

    @Test
    void keepsTheStorageObservabilitySuiteAtomicAndOrdered() {
        ComponentPlanFactory factory = new ComponentPlanFactory(temporaryDirectory);

        InstallPlan plan = factory.create(snapshot(List.of(group("storage_observability", true))));

        assertThat(plan.steps()).extracting(InstallStep::key).containsExactly(
                "29-install-helm", "30-create-namespace", "47-install-openebs", "46-prepare-storage-workers",
                "49-install-minio", "35-install-loki", "48-install-alloy");
        assertThat(plan.steps().subList(3, 7)).extracting(InstallStep::componentGroupKey)
                .containsOnly("storage_observability");
        assertThat(plan.require("47-install-openebs").componentGroupKey()).isNull();
        assertThat(plan.require("47-install-openebs").stageKey()).isEqualTo("component_prerequisite");
        assertThat(plan.steps().subList(3, 7)).extracting(InstallStep::stepOrderInStage)
                .containsExactly(1, 2, 3, 4);
    }

    @Test
    void usesTheActualMinioMediaDirectoryAndDoesNotCreateASeparateMetricsServerStep() {
        ComponentPlanFactory factory = new ComponentPlanFactory(temporaryDirectory);

        InstallPlan storagePlan = factory.create(snapshot(List.of(group("storage_observability", true))));
        InstallPlan prometheusPlan = factory.create(snapshot(List.of(group("prometheus", true))));

        assertThat(storagePlan.require("49-install-minio").resources()).singleElement().satisfies(resource ->
                assertThat(resource.localPath().toString().replace('\\', '/'))
                        .endsWith("kube-media/03.setup_file/vunknown/minio"));
        assertThat(prometheusPlan.steps()).extracting(InstallStep::key).containsExactly(
                "29-install-helm", "30-create-namespace", "37-prepare-prometheus-workers",
                "38-install-prometheus");
    }

    @Test
    void excludesAllComponentStepsWhenNoComponentGroupIsEnabledAndAppendsToBasePlan() {
        ComponentPlanFactory componentPlans = new ComponentPlanFactory(temporaryDirectory);
        InstallationSnapshotPayload disabled = snapshot(List.of(group("traefik", false)));

        assertThat(componentPlans.create(disabled).steps()).isEmpty();
        InstallPlan combined = new InstallPlanAssembler(
                new BaseInstallPlanFactory(temporaryDirectory), componentPlans)
                .forNewCluster(snapshot(List.of(group("traefik", true))));
        assertThat(combined.steps()).hasSize(19);
        assertThat(combined.steps().get(6).key()).isEqualTo("16-install-containerd");
        assertThat(combined.steps().get(7).key()).isEqualTo("29-install-helm");
        assertThat(combined.steps().get(8).key()).isEqualTo("17-install-registry");
        assertThat(combined.steps().get(15).key()).isEqualTo("web-verify-cluster-health");
        assertThat(combined.steps().get(16).key()).isEqualTo("30-create-namespace");
        assertThat(combined.require("29-install-helm").stageKey()).isEqualTo("container_runtime");
        assertThat(combined.require("29-install-helm").stepOrderInStage()).isEqualTo(2);
        assertThat(combined.steps()).filteredOn(step -> "29-install-helm".equals(step.key())).hasSize(1);
        assertThat(new InstallPlanAssembler(new BaseInstallPlanFactory(temporaryDirectory), componentPlans)
                .forNewCluster(disabled).steps()).extracting(InstallStep::key)
                .doesNotContain("29-install-helm", "47-install-openebs");
        assertThat(combined.steps().get(18).key()).isEqualTo("44-setup-etcd-backup");
        assertThat(combined.steps().get(18).type()).isEqualTo(InstallStep.StepType.MAINTENANCE);
        assertThat(combined.steps().get(18).stageKey()).isEqualTo("etcd_backup");
    }

    @Test
    void sendsKubemateMediaDirectoryToTheJobResourceDirectory() {
        ComponentPlanFactory factory = new ComponentPlanFactory(temporaryDirectory);

        InstallStep step = factory.create(snapshot(List.of(group("kubemate", true))))
                .require("31-install-kubemate-ui");

        assertThat(step.resources()).hasSize(1);
        assertThat(step.resources().get(0).kind()).isEqualTo("directory");
        assertThat(step.resources().get(0).localPath().toString().replace('\\', '/'))
                .endsWith("kube-media/03.setup_file/vunknown/kubemate");
        assertThat(step.resources().get(0).remotePath())
                .endsWith("/resources/kubemate/31-install-kubemate-ui");
    }

    @Test
    void installsTheNfsChartWithoutTheRemovedOfflineImageArchive() {
        ComponentPlanFactory factory = new ComponentPlanFactory(temporaryDirectory);

        InstallPlan plan = factory.create(snapshot(List.of(group("nfs", true))));

        assertThat(plan.steps()).extracting(InstallStep::key).containsExactly(
                "29-install-helm", "30-create-namespace", "32-configure-nfs-exports",
                "32-install-nfs", "32-mount-nfs-workers");
        assertThat(plan.steps().subList(0, 2)).extracting(InstallStep::stageKey)
                .containsExactly("container_runtime", "component_prerequisite");
        assertThat(plan.steps().subList(2, 5)).allSatisfy(step -> {
            assertThat(step.stageKey()).isEqualTo("nfs");
            assertThat(step.stageName()).isEqualTo("部署 NFS 组件");
            assertThat(step.stageOrder()).isEqualTo(6);
        });
        assertThat(plan.steps().subList(2, 5)).extracting(InstallStep::stepOrderInStage)
                .containsExactly(1, 2, 3);
        assertThat(plan.require("32-install-nfs").resources()).singleElement().satisfies(resource ->
                assertThat(resource.localPath().toString().replace('\\', '/'))
                        .endsWith("kube-media/03.setup_file/vunknown/helmapp/nfs/nfs-subdir-external-provisioner"));
    }

    @Test
    void installsRedisSentinelFromItsFrozenOfflineMedia() {
        ComponentPlanFactory factory = new ComponentPlanFactory(temporaryDirectory);

        InstallPlan plan = factory.create(snapshot(List.of(group("redis_sentinel", true))));

        assertThat(plan.steps()).extracting(InstallStep::key).containsExactly(
                "29-install-helm", "30-create-namespace", "47-install-openebs", "43-install-redis-sentinel");
        assertThat(plan.require("43-install-redis-sentinel").componentGroupKey())
                .isEqualTo("redis_sentinel");
        assertThat(plan.require("43-install-redis-sentinel").stageKey()).isEqualTo("redis_sentinel");
        assertThat(plan.require("43-install-redis-sentinel").resources()).singleElement()
                .satisfies(resource -> assertThat(resource.localPath().toString().replace('\\', '/'))
                        .endsWith("kube-media/03.setup_file/vunknown/helmapp/redis"));
    }

    @Test
    void sharesOpenEbsBetweenMinioAndRedisAndKeepsItForRedisOnlyRequests() {
        ComponentPlanFactory factory = new ComponentPlanFactory(temporaryDirectory);
        InstallationSnapshotPayload payload = snapshot(List.of(
                group("storage_observability", true), group("redis_sentinel", true)));
        InstallPlan both = factory.create(payload);
        assertThat(both.steps()).filteredOn(step -> "47-install-openebs".equals(step.key())).hasSize(1);
        assertThat(both.steps().get(2).key()).isEqualTo("47-install-openebs");
        assertThat(both.require("47-install-openebs").stepOrderInStage()).isEqualTo(2);
        assertThat(both.require("47-install-openebs").resources()).singleElement()
                .satisfies(resource -> assertThat(resource.remotePath())
                        .endsWith("/resources/shared/47-install-openebs"));
        InstallPlan redisOnly = new InstallPlanAssembler(new BaseInstallPlanFactory(temporaryDirectory), factory)
                .forExistingCluster(payload, java.util.Set.of("redis_sentinel"));
        assertThat(redisOnly.steps()).extracting(InstallStep::key).containsExactly(
                "29-install-helm", "30-create-namespace", "47-install-openebs", "43-install-redis-sentinel");
        assertThat(redisOnly.steps()).extracting(InstallStep::componentGroupKey)
                .doesNotContain("storage_observability");
    }

    @Test
    void installsHelmWithoutRequiringTheNotYetInitializedKubernetesApi() throws Exception {
        Path root = InstallPlanFactory.discoverProjectRoot(Path.of(""));
        assertThat(java.nio.file.Files.readString(root.resolve(
                "scripts/steps/phase2_k8s_base/29-install-helm.sh")))
                .contains("helm version --short").doesNotContain("helm list", "kubectl");
    }

    private static InstallationSnapshotPayload snapshot(List<InstallationSnapshotPayload.ComponentGroup> groups) {
        Cluster cluster = new Cluster("component-plan");
        ReflectionTestUtils.setField(cluster, "id", 1L);
        cluster.updateInstallationConfiguration("/data/kubernetes", "REGISTRY");
        Node node = new Node(cluster);
        ReflectionTestUtils.setField(node, "id", 2L);
        node.update("cp-1", "10.0.0.1", "", "control_plane", "root", 22);
        return InstallationSnapshotPayload.capture(cluster, List.of(node), groups, Map.of());
    }

    private static InstallationSnapshotPayload.ComponentGroup group(String key, boolean enabled) {
        return new InstallationSnapshotPayload.ComponentGroup(key, enabled, Map.of());
    }
}
