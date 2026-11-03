package io.kubefactory.installer;

import io.kubefactory.cluster.Cluster;
import io.kubefactory.cluster.ClusterComponent;
import io.kubefactory.cluster.ClusterComponentRepository;
import io.kubefactory.cluster.ClusterRepository;
import io.kubefactory.cluster.Node;
import io.kubefactory.cluster.NodeRepository;
import io.kubefactory.job.JobEvent;
import io.kubefactory.job.JobEventRepository;
import io.kubefactory.job.JobExecutor;
import io.kubefactory.job.JobRepository;
import java.nio.file.Path;
import java.nio.file.Files;
import org.springframework.beans.factory.annotation.Autowired;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:precheck-service;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=validate"
})
class PrecheckServiceTest {

    @Autowired
    ClusterRepository clusters;

    @Autowired
    NodeRepository nodes;

    @Autowired
    ClusterComponentRepository components;

    @Autowired
    JobRepository jobs;

    @Autowired
    JobExecutor executor;

    @Autowired
    PrecheckService service;

    @Autowired
    PrecheckResultRepository results;

    @Autowired
    JobEventRepository events;

    @Autowired
    InstallService installs;

    @Autowired
    ClusterSettingsService settings;

    @MockBean
    RemoteStepRunner runner;

    Cluster cluster;
    Node node;

    @TempDir
    Path mediaDirectory;

    @BeforeEach
    void setUp() throws Exception {
        Files.createDirectories(mediaDirectory.resolve("01.rpm_package"));
        Files.writeString(mediaDirectory.resolve("01.rpm_package/k8srepo_kylinos_sp3_amd64.tar.gz"), "repo");
        Files.writeString(mediaDirectory.resolve("01.rpm_package/kubeadm-v1.30.14-100y-amd64"), "kubeadm");
        Files.createDirectories(mediaDirectory.resolve("02.container_runtime"));
        Files.createDirectories(mediaDirectory.resolve("04.registry"));
        Files.createDirectories(mediaDirectory.resolve("03.setup_file"));
        Files.writeString(mediaDirectory.resolve("03.setup_file/kube-flannel.yml"), "flannel");
        settings.updateGlobalSettings(Map.of("paths", Map.of(
                "install_media", mediaDirectory.toString())));
        cluster = new Cluster("precheck-" + System.nanoTime());
        cluster.update(null, null, "1.30.14", null, null, null, null, null, null);
        cluster = clusters.save(cluster);
        cluster.markNodeTestStatus("success");
        cluster = clusters.saveAndFlush(cluster);
        node = new Node(cluster);
        node.update("cp-a", "10.0.0.1", "", "control_plane", "root", 22);
        node.completeNodeTest("kylin", "V10", "amd64");
        node = nodes.saveAndFlush(node);
        Node worker = new Node(cluster);
        worker.update("worker-a", "10.0.0.2", "", "worker", "root", 22);
        worker.completeNodeTest("kylin", "V10", "amd64");
        nodes.saveAndFlush(worker);
        Node registry = new Node(cluster);
        registry.update("registry", "10.0.0.9", "", "registry", "root", 22);
        registry.completeNodeTest("kylin", "V10", "amd64");
        nodes.saveAndFlush(registry);
    }

    @AfterEach
    void cleanUp() {
        clusters.deleteAll();
    }

    @Test
    void kylinOperatingSystemUsesWarningSeverityButPassesWithoutRisk() throws Exception {
        stubHealthyPrecheck();
        long jobId = service.start(cluster.getId());
        assertThat(executor.awaitIdle(5, TimeUnit.SECONDS)).isTrue();

        assertThat(jobs.findById(jobId).orElseThrow().getStatus()).isEqualTo("success");
        assertThat(results.findByJobIdOrderByNodeIdAscIdAsc(jobId))
                .filteredOn(result -> "os".equals(result.getCheckKey()))
                .hasSize(3).allSatisfy(result -> {
                    assertThat(result.getSeverity()).isEqualTo("warning");
                    assertThat(result.getStatus()).isEqualTo("pass");
                    assertThat(result.getMessage()).contains("kylin", "V10");
                });
    }

    @ParameterizedTest
    @ValueSource(strings = { "ubuntu", "centos", "unknown" })
    void nonKylinOperatingSystemsWarnAboutCompatibilityWithoutFailingTheJob(String osType) throws Exception {
        for (Node configuredNode : nodes.findByClusterIdOrderById(cluster.getId())) {
            configuredNode.completeNodeTest(osType, "22.04", "amd64");
            nodes.saveAndFlush(configuredNode);
        }
        when(runner.runCommandCapture(anyLong(), any(Cluster.class), any(Node.class),
                eq("web-precheck-node-env"), any(), any()))
                .thenReturn(new RemoteStepRunner.CommandOutcome(0, healthyOutput(
                        "__KF__OS_RELEASE__ID=\"" + osType + "\"\n__KF__OS_RELEASE__VERSION_ID=\"22.04\"\n"),
                        "", "logs/precheck.log"));
        long jobId = service.start(cluster.getId());
        assertThat(executor.awaitIdle(5, TimeUnit.SECONDS)).isTrue();

        assertThat(jobs.findById(jobId).orElseThrow().getStatus()).isEqualTo("success");
        assertThat(results.findByJobIdOrderByNodeIdAscIdAsc(jobId))
                .filteredOn(result -> "os".equals(result.getCheckKey()))
                .hasSize(3).allSatisfy(result -> {
                    assertThat(result.getSeverity()).isEqualTo("warning");
                    assertThat(result.getStatus()).isEqualTo("warning");
                    assertThat(result.getMessage()).contains("未识别为麒麟系统", osType, "22.04");
                    assertThat(result.getDetail()).contains("不兼容风险");
                });
        assertThat(nodes.findById(node.getId()).orElseThrow().getNodeTestStatus()).isEqualTo("success");
    }

    @Test
    void nonRootWithVerifiedSudoPassesWithoutHostnameOrSwapChecks() throws Exception {
        when(runner.runCommandCapture(anyLong(), any(Cluster.class), any(Node.class),
                eq("web-precheck-node-env"), any(), any()))
                .thenReturn(new RemoteStepRunner.CommandOutcome(
                        0, healthyOutput("""
                                __KF__USER=0
                                __KF__LOGIN_USER=1000
                                __KF__PRIVILEGE_MODE=sudo
                                __KF__SWAP=512
                                __KF__HOSTNAME=legacy-hostname
                                """), "", "logs/cp-a.log"));

        long jobId = service.start(cluster.getId());
        assertThat(executor.awaitIdle(5, TimeUnit.SECONDS)).isTrue();

        assertThat(jobs.findById(jobId).orElseThrow().getStatus()).isEqualTo("success");
        assertThat(results.findByJobIdOrderByNodeIdAscIdAsc(jobId))
                .filteredOn(result -> "cp-a".equals(result.getNode().getHostname())
                        && "user".equals(result.getCheckKey()))
                .extracting(PrecheckResult::getStatus)
                .containsExactly("pass");
        assertThat(results.findByJobIdOrderByNodeIdAscIdAsc(jobId))
                .extracting(PrecheckResult::getCheckKey).doesNotContain("swap", "hostname");
        assertThat(PrecheckService.CHECK_COMMAND).doesNotContain("__KF__SWAP=", "__KF__HOSTNAME=", "SwapTotal");
        assertThat(events.findTop100ByJobIdAndIdGreaterThanOrderById(jobId, 0))
                .filteredOn(event -> "precheck.result".equals(event.getType()))
                .extracting(JobEvent::getPayload)
                .anySatisfy(payload -> assertThat(payload).containsEntry("check_key", "user"));
    }

    @Test
    void ignoresLegacyParentPathSafetyFailuresAndDoesNotReportAPathSafetyResult() throws Exception {
        when(runner.runCommandCapture(anyLong(), any(Cluster.class), any(Node.class),
                eq("web-precheck-node-env"), any(), any()))
                .thenReturn(new RemoteStepRunner.CommandOutcome(0, healthyOutput("""
                        __KF__WORK_PATH=fail
                        __KF__WORK_PATH_DETAIL=KF_FILE_ERROR: /home/app: 属主 UID=1002，不属于当前登录账号
                        """), "", "logs/path-check.log"));
        long jobId = service.start(cluster.getId());
        assertThat(executor.awaitIdle(5, TimeUnit.SECONDS)).isTrue();
        assertThat(jobs.findById(jobId).orElseThrow().getStatus()).isEqualTo("success");
        assertThat(results.findByJobIdOrderByNodeIdAscIdAsc(jobId))
                .extracting(PrecheckResult::getCheckKey)
                .doesNotContain("work_path");
        assertThat(results.findByJobIdOrderByNodeIdAscIdAsc(jobId))
                .filteredOn(result -> List.of("ssh", "user").contains(result.getCheckKey()))
                .allSatisfy(result -> assertThat(result.getStatus()).isEqualTo("pass"));
    }

    @Test
    void errorSeverityFailuresFailNodeAndJobAndPersistStructuredResults() throws Exception {
        when(runner.runCommandCapture(anyLong(), any(Cluster.class), any(Node.class),
                eq("web-precheck-node-env"), any(), any()))
                .thenReturn(new RemoteStepRunner.CommandOutcome(
                        0, healthyOutput("""
                                __KF__USER=0
                                __KF__CPU=1
                                __KF__MEM=1024
                                __KF__BASH=missing
                                __KF__PORT_6443=used
                                __KF__ARCH=aarch64
                                """), "", "logs/cp-a.log"));

        long jobId = service.start(cluster.getId());
        assertThat(executor.awaitIdle(5, TimeUnit.SECONDS)).isTrue();

        assertThat(jobs.findById(jobId).orElseThrow().getStatus()).isEqualTo("failed");
        assertThat(results.findByJobIdOrderByNodeIdAscIdAsc(jobId))
                .filteredOn(result -> "fail".equals(result.getStatus()))
                .extracting(PrecheckResult::getCheckKey)
                .contains("cpu", "memory", "bash", "ports", "system_drift");
        assertThat(nodes.findById(node.getId()).orElseThrow().getNodeTestStatus()).isEqualTo("stale");
        assertThat(clusters.findById(cluster.getId()).orElseThrow().getNodeTestStatus()).isEqualTo("stale");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> installs.start(cluster.getId(), List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("stale");
    }

    @Test
    void rejectsUnverifiedOrNonRootExecutionAsAnError() throws Exception {
        when(runner.runCommandCapture(anyLong(), any(Cluster.class), any(Node.class),
                eq("web-precheck-node-env"), any(), any()))
                .thenReturn(new RemoteStepRunner.CommandOutcome(0, healthyOutput("""
                        __KF__USER=1000
                        __KF__LOGIN_USER=1000
                        __KF__PRIVILEGE_MODE=unverified
                        """), "", "logs/cp-a.log"));
        long jobId = service.start(cluster.getId());
        assertThat(executor.awaitIdle(5, TimeUnit.SECONDS)).isTrue();
        assertThat(jobs.findById(jobId).orElseThrow().getStatus()).isEqualTo("failed");
        assertThat(results.findByJobIdOrderByNodeIdAscIdAsc(jobId))
                .filteredOn(result -> "user".equals(result.getCheckKey()))
                .allSatisfy(result -> {
                    assertThat(result.getSeverity()).isEqualTo("error");
                    assertThat(result.getStatus()).isEqualTo("fail");
                });
    }

    @Test
    void twoControlPlanesFailTheControlPlaneCountCheck() throws Exception {
        Node secondControl = new Node(cluster);
        secondControl.update("cp-b", "10.0.0.3", "", "control_plane", "root", 22);
        secondControl.completeNodeTest("kylin", "V10", "amd64");
        nodes.saveAndFlush(secondControl);
        stubHealthyPrecheck();

        long jobId = service.start(cluster.getId());
        assertThat(executor.awaitIdle(5, TimeUnit.SECONDS)).isTrue();

        assertThat(jobs.findById(jobId).orElseThrow().getStatus()).isEqualTo("failed");
        assertThat(results.findByJobIdOrderByNodeIdAscIdAsc(jobId))
                .filteredOn(result -> "control_plane_count".equals(result.getCheckKey()))
                .extracting(PrecheckResult::getStatus)
                .containsOnly("fail");
    }

    @Test
    void missingOfflineMediaDirectoryFailsPrecheck() throws Exception {
        Path missingDirectory = mediaDirectory.resolve("missing-media");
        settings.updateGlobalSettings(Map.of("paths", Map.of(
                "install_media", missingDirectory.toString())));
        stubHealthyPrecheck();

        long jobId = service.start(cluster.getId());
        assertThat(executor.awaitIdle(5, TimeUnit.SECONDS)).isTrue();

        assertThat(jobs.findById(jobId).orElseThrow().getStatus()).isEqualTo("failed");
        assertThat(results.findByJobIdOrderByNodeIdAscIdAsc(jobId))
                .filteredOn(result -> "offline_media".equals(result.getCheckKey()))
                .extracting(PrecheckResult::getStatus)
                .containsOnly("fail");
    }

    @Test
    void incompleteOfflineMediaFailsPrecheckBeforeInstallation() throws Exception {
        Files.delete(mediaDirectory.resolve("01.rpm_package/k8srepo_kylinos_sp3_amd64.tar.gz"));
        stubHealthyPrecheck();

        long jobId = service.start(cluster.getId());
        assertThat(executor.awaitIdle(5, TimeUnit.SECONDS)).isTrue();

        assertThat(jobs.findById(jobId).orElseThrow().getStatus()).isEqualTo("failed");
        assertThat(results.findByJobIdOrderByNodeIdAscIdAsc(jobId))
                .filteredOn(result -> "offline_media".equals(result.getCheckKey()))
                .allSatisfy(result -> {
                    assertThat(result.getStatus()).isEqualTo("fail");
                    assertThat(result.getMessage()).contains("repo_source");
                });
    }

    @Test
    void rejectsNfsServerAddressThatDoesNotMatchAnyTestedNodeBeforeRemotePrecheckStarts() {
        cluster.updateKubemateEnabled(true);
        clusters.saveAndFlush(cluster);
        components.saveAndFlush(new ClusterComponent(cluster, "nfs", true,
                "{\"server_address\":\"192.160.0.160\",\"share_path\":\"/data/nfs\","
                        + "\"worker_mount_path\":\"/data/nfs\",\"storage_class\":\"nfs-storage\","
                        + "\"exports_mode\":\"managed\"}"));

        assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> service.start(cluster.getId())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("NFS 服务端地址“192.160.0.160”未匹配任何通过节点测试的集群节点")
                .hasMessageContaining("worker-a（10.0.0.2）")
                .hasMessageContaining("导出模式改为“外部”");
    }

    @Test
    void enabledMinioRequiresFourConfiguredWorkersBeforeRemotePrecheckStarts() {
        cluster.updateKubemateEnabled(true);
        clusters.saveAndFlush(cluster);
        components.saveAndFlush(new ClusterComponent(cluster, "storage_observability", true));

        assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> service.start(cluster.getId())))
                .isInstanceOf(MinioWorkerCountException.class)
                .hasMessageContaining("至少需要 4 个工作节点，当前为 1 个");
    }

    private void stubHealthyPrecheck() {
        when(runner.runCommandCapture(anyLong(), any(Cluster.class), any(Node.class),
                eq("web-precheck-node-env"), any(), any()))
                .thenReturn(new RemoteStepRunner.CommandOutcome(
                        0, healthyOutput(""), "", "logs/precheck.log"));
    }

    @Test
    void enabledRedisWithoutPasswordFailsBeforePrecheckOrInstallationCreatesAJob() {
        cluster.updateKubemateEnabled(true);
        clusters.saveAndFlush(cluster);
        components.saveAndFlush(new ClusterComponent(cluster, "redis_sentinel", true, "{}"));
        long jobCount = jobs.count();
        assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> service.start(cluster.getId())))
                .isInstanceOf(InstallationReadinessException.class).hasMessageContaining("必须配置密码");
        assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> installs.start(cluster.getId())))
                .isInstanceOf(InstallationReadinessException.class).hasMessageContaining("必须配置密码");
        assertThat(jobs.count()).isEqualTo(jobCount);
    }

    private static String healthyOutput(String overrides) {
        return """
                __KF__USER=0
                __KF__LOGIN_USER=0
                __KF__PRIVILEGE_MODE=root
                __KF__OS=Kylin Linux Advanced Server V10
                __KF__OS_RELEASE__ID="kylin"
                __KF__OS_RELEASE__VERSION_ID="V10"
                __KF__OS_RELEASE__PRETTY_NAME="Kylin Linux Advanced Server V10"
                __KF__CPU=4
                __KF__MEM=8192
                __KF__DISK=20480
                __KF__ARCH=x86_64
                __KF__BASH=present
                __KF__SYSTEMD=present
                __KF__PORT_6443=free
                __KF__PORT_2379=free
                __KF__PORT_2380=free
                __KF__PORT_10250=free
                __KF__PORT_10257=free
                __KF__PORT_10259=free
                """ + overrides;
    }
}
