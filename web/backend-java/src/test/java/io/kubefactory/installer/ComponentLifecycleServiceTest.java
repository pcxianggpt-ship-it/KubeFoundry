package io.kubefactory.installer;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.kubefactory.cluster.Cluster;
import io.kubefactory.cluster.ClusterComponent;
import io.kubefactory.cluster.ClusterComponentRepository;
import io.kubefactory.cluster.ClusterComponentState;
import io.kubefactory.cluster.ClusterComponentStateRepository;
import io.kubefactory.cluster.ClusterRepository;
import io.kubefactory.cluster.Node;
import io.kubefactory.cluster.NodeRepository;
import io.kubefactory.job.JobExecutor;
import io.kubefactory.job.JobRepository;
import io.kubefactory.job.JobService;
import io.kubefactory.job.JobStepRepository;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:component-lifecycle-service;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=validate",
        "kubefactory.project-dir=target/component-lifecycle-media"
})
class ComponentLifecycleServiceTest {
    @Autowired ComponentLifecycleService service;
    @Autowired ClusterRepository clusters;
    @Autowired ClusterComponentRepository components;
    @Autowired ClusterComponentStateRepository states;
    @Autowired NodeRepository nodes;
    @Autowired JobRepository jobs;
    @Autowired JobStepRepository steps;
    @Autowired InstallationSnapshotRepository snapshotRepository;
    @Autowired ObjectMapper mapper;
    @SpyBean JobService jobService;
    @SpyBean ComponentMediaService media;
    @SpyBean InstallationSnapshotService snapshots;
    @MockBean JobExecutor executor;

    @BeforeEach
    void media() throws Exception {
        Path root = Path.of("target/component-lifecycle-media");
        Files.createDirectories(root.resolve("kube-media/02.container_runtime"));
        Files.writeString(root.resolve("kube-media/02.container_runtime/helm-v4.0.0-linux-amd64.tar.gz"), "helm");
        Path traefik = root.resolve("kube-media/03.setup_file/v1.30.14/traefik/3.3");
        Files.createDirectories(traefik);
        Files.writeString(traefik.resolve("traefik.yaml"), "apiVersion: v1\n");
    }

    @AfterEach
    void cleanup() { clusters.deleteAll(); }

    @Test
    void uninstallStartsWithReadinessAndKeepsTheRetainArgumentAndFrozenSnapshot() throws Exception {
        Cluster cluster = preparedCluster();

        long jobId = service.start(cluster.getId(), "traefik", "uninstall", "traefik", false);

        assertThat(jobs.findById(jobId).orElseThrow().getType()).isEqualTo("component_uninstall");
        assertThat(steps.findByJobIdOrderByOrder(jobId)).extracting(step -> step.getStepKey())
                .containsExactly("require-component-cluster-ready", "29-install-helm", "uninstall-component-traefik");
        assertThat(state(cluster).getStatus()).isEqualTo(ClusterComponentState.UNINSTALLING);
        assertThat(state(cluster).getLastJobId()).isEqualTo(jobId);
        InstallationSnapshotPayload payload = mapper.readValue(
                snapshotRepository.findByJobId(jobId).orElseThrow().getSnapshotJson(), InstallationSnapshotPayload.class);
        assertThat(payload.componentConfigurationVersion()).isEqualTo(cluster.getComponentConfigVersion());
        assertThat(payload.mediaChecksums()).containsKey("kube-media/02.container_runtime/helm-v4.0.0-linux-amd64.tar.gz");
        assertThat(payload.runtimeSettings()).containsKey(node(cluster).getId());
        ArgumentCaptor<JobService.JobDefinition> submitted = ArgumentCaptor.forClass(JobService.JobDefinition.class);
        verify(jobService).submit(submitted.capture());
        assertThat(submitted.getValue().steps()).extracting(JobService.StepDefinition::stageOrder)
                .containsExactly(1, 2, 3);
        verify(executor).submit(any());
    }

    @Test
    void reinstallKeepsAnUninstallStepBeforeItsInstallationPlan() {
        Cluster cluster = preparedCluster();

        long jobId = service.start(cluster.getId(), "traefik", "reinstall", "traefik", false);

        assertThat(jobs.findById(jobId).orElseThrow().getType()).isEqualTo("component_reinstall");
        assertThat(steps.findByJobIdOrderByOrder(jobId)).extracting(step -> step.getStepKey())
                .containsExactly("require-component-cluster-ready", "29-install-helm", "uninstall-component-traefik",
                        "30-create-namespace", "36-install-traefik");
        assertThat(state(cluster).getStatus()).isEqualTo(ClusterComponentState.REINSTALLING);
    }

    @Test
    void redisReinstallReusesVerifiedSharedDependenciesAndForcesOnlyRedis() {
        Path root = Path.of("target/component-lifecycle-media");
        InstallStep helm = InstallStep.componentScript("29-install-helm", "Helm", "primary_control_plane",
                root.resolve("helm.sh"), null, "serial", 1, true, "");
        InstallStep namespace = InstallStep.componentScript("30-create-namespace", "命名空间", "primary_control_plane",
                root.resolve("namespace.sh"), null, "serial", 1, true, "");
        InstallStep openebs = InstallStep.componentScript("47-install-openebs", "OpenEBS", "primary_control_plane",
                root.resolve("openebs.sh"), null, "serial", 1, true, "")
                .withVerification(root.resolve("verify-openebs.sh"));
        InstallStep redis = InstallStep.componentScript("43-install-redis-sentinel", "Redis", "primary_control_plane",
                root.resolve("redis.sh"), "redis_sentinel", "serial", 1, true, "");

        List<InstallStep> actual = ComponentLifecycleService.reinstallSteps(
                new InstallPlan(List.of(helm, namespace, openebs, redis)), "redis_sentinel");

        assertThat(actual).extracting(InstallStep::key)
                .containsExactly("30-create-namespace", "47-install-openebs", "43-install-redis-sentinel");
        assertThat(actual.get(0)).isSameAs(namespace);
        assertThat(actual.get(1)).isSameAs(openebs);
        assertThat(actual.get(1).type()).isEqualTo(InstallStep.StepType.INSTALL);
        assertThat(actual.get(1).verifyScript()).isEqualTo(openebs.verifyScript());
        assertThat(actual.get(2).type()).isEqualTo(InstallStep.StepType.MAINTENANCE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"nfs", "prometheus"})
    void unsafeLocalDataClearingIsRejectedBeforeJobAdmission(String group) {
        Cluster cluster = preparedCluster();

        assertThatThrownBy(() -> service.start(cluster.getId(), group, "uninstall", group, true))
                .hasMessageContaining("暂不支持清除数据");

        assertThat(jobs.count()).isZero();
        verify(executor, never()).submit(any());
    }

    @Test
    void aConfirmationTypoCannotSubmitAMaintenanceJob() {
        Cluster cluster = preparedCluster();

        assertThatThrownBy(() -> service.start(cluster.getId(), "traefik", "uninstall", "wrong", false))
                .hasMessageContaining("准确输入");

        assertThat(jobs.count()).isZero();
    }

    @Test
    void anActiveInstallerOperationPreventsAnotherGroupFromStarting() {
        Cluster cluster = preparedCluster();
        components.saveAndFlush(new ClusterComponent(cluster, "kubemate", true, "{}"));
        ClusterComponentState second = new ClusterComponentState(cluster, "kubemate");
        second.markInstalled("1.0", null);
        states.saveAndFlush(second);
        service.start(cluster.getId(), "traefik", "uninstall", "traefik", false);

        assertThatThrownBy(() -> service.start(cluster.getId(), "kubemate", "uninstall", "kubemate", false))
                .isInstanceOf(ActiveInstallerJobException.class);

        assertThat(jobs.count()).isEqualTo(1);
        assertThat(states.findByClusterIdAndComponentKey(cluster.getId(), "kubemate").orElseThrow().getStatus())
                .isEqualTo(ClusterComponentState.INSTALLED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"component", "node"})
    void configurationChangesWhilePreparingMediaRejectTheOldPlan(String configuration) {
        Cluster cluster = preparedCluster();
        doAnswer(invocation -> {
            if ("component".equals(configuration)) clusters.markComponentConfigurationChanged(cluster.getId());
            else clusters.markNodeConfigurationChanged(cluster.getId());
            return invocation.callRealMethod();
        }).when(media).verifyAndChecksum(any());

        assertThatThrownBy(() -> service.start(cluster.getId(), "traefik", "uninstall", "traefik", false))
                .hasMessageContaining("组件或节点配置已变化");

        assertThat(jobs.count()).isZero();
        assertThat(state(cluster).getStatus()).isEqualTo(ClusterComponentState.INSTALLED);
        verify(executor, never()).submit(any());
    }

    @Test
    void snapshotFailureRollsBackTheJobAndTheOperationState() {
        Cluster cluster = preparedCluster();
        doThrow(new IllegalStateException("snapshot test failure")).when(snapshots)
                .capture(anyLong(), any(Cluster.class), any(InstallationSnapshotPayload.class), anyMap());

        assertThatThrownBy(() -> service.start(cluster.getId(), "traefik", "uninstall", "traefik", false))
                .hasMessage("snapshot test failure");

        assertThat(jobs.count()).isZero();
        assertThat(steps.count()).isZero();
        assertThat(state(cluster).getStatus()).isEqualTo(ClusterComponentState.INSTALLED);
        assertThat(state(cluster).getLastJobId()).isNull();
        verify(executor, never()).submit(any());
    }

    @Test
    void aStaleNodeTestCannotSubmitAComponentOperation() {
        Cluster cluster = preparedCluster();
        cluster.markNodeTestStatus("stale");
        clusters.saveAndFlush(cluster);

        assertThatThrownBy(() -> service.start(cluster.getId(), "traefik", "uninstall", "traefik", false))
                .hasMessageContaining("节点测试状态必须为 success");

        assertThat(jobs.count()).isZero();
    }

    private Cluster preparedCluster() {
        Cluster cluster = new Cluster("component-lifecycle-" + System.nanoTime());
        cluster.update(null, null, "1.30.14", "10.244.0.0/16", "10.96.0.0/12", "registry", "10.0.0.20", 5000, null);
        cluster.updateInstallationConfiguration("/data/kubernetes", "REGISTRY");
        cluster.updateKubemateEnabled(true);
        cluster.markNodeTestStatus("success");
        cluster.markInstallationStarted();
        cluster.markInstallationFinished(true);
        clusters.saveAndFlush(cluster);
        Node node = new Node(cluster);
        node.update("cp", "10.0.0.10", "", "control_plane", "root", 22);
        node.completeNodeTest("linux", "test", "amd64");
        nodes.saveAndFlush(node);
        components.saveAndFlush(new ClusterComponent(cluster, "traefik", true, "{}"));
        ClusterComponentState state = new ClusterComponentState(cluster, "traefik");
        state.markInstalled("1.0", null);
        states.saveAndFlush(state);
        return cluster;
    }

    private Node node(Cluster cluster) { return nodes.findByClusterIdOrderById(cluster.getId()).get(0); }
    private ClusterComponentState state(Cluster cluster) {
        return states.findByClusterIdAndComponentKey(cluster.getId(), "traefik").orElseThrow();
    }
}
