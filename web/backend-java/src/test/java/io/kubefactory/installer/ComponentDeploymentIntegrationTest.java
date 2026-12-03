package io.kubefactory.installer;

import io.kubefactory.cluster.*;
import io.kubefactory.job.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:component-deployment;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
    "spring.jpa.hibernate.ddl-auto=validate", "kubefactory.project-dir=target/component-deployment-media"
})
@org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
class ComponentDeploymentIntegrationTest {
    @Autowired org.springframework.test.web.servlet.MockMvc mvc;
    @Autowired com.fasterxml.jackson.databind.ObjectMapper mapper;
    @Autowired ClusterRepository clusters;
    @Autowired ClusterComponentRepository components;
    @Autowired ClusterComponentStateRepository states;
    @Autowired NodeRepository nodes;
    @Autowired JobRepository jobs;
    @Autowired JobStepRepository steps;
    @Autowired ComponentDeploymentService service;
    @Autowired ComponentInstallationStateService componentStates;
    @MockBean JobExecutor executor;
    @SpyBean InstallPlanAssembler assembler;

    @BeforeEach void media() throws Exception {
        Path root = Path.of("target/component-deployment-media");
        Files.createDirectories(root.resolve("kube-media/02.container_runtime"));
        Files.writeString(root.resolve("kube-media/02.container_runtime/helm-v4.0.0-linux-amd64.tar.gz"), "helm");
        Path traefik = root.resolve("kube-media/03.setup_file/v1.30.14/traefik/3.3");
        Files.createDirectories(traefik);
        Files.writeString(traefik.resolve("traefik.yaml"), "apiVersion: v1\n");
    }
    @AfterEach void cleanup() { org.mockito.Mockito.reset(assembler); clusters.deleteAll(); }
    private Cluster cluster() {
        Cluster cluster = clusters.saveAndFlush(new Cluster("component-deploy-" + System.nanoTime()));
        cluster.update(null, null, "1.30.14", "10.244.0.0/16", "10.96.0.0/12", "registry", "10.0.0.20", 5000, null);
        cluster.updateInstallationConfiguration("/data/kubernetes", "REGISTRY");
        cluster.markNodeTestStatus("success");
        cluster.markInstallationStarted(); cluster.markInstallationFinished(true);
        clusters.saveAndFlush(cluster);
        Node node = new Node(cluster);
        node.update("control", "10.0.0.10", "", "control_plane", "root", 22);
        node.completeNodeTest("linux", "test", "amd64"); nodes.saveAndFlush(node);
        components.saveAndFlush(new ClusterComponent(cluster, "traefik", false, "{}"));
        states.saveAndFlush(new ClusterComponentState(cluster, "traefik"));
        components.saveAndFlush(new ClusterComponent(cluster, "kubemate", true, "{}"));
        var installed = new ClusterComponentState(cluster, "kubemate"); installed.markInstalled("1", null); states.saveAndFlush(installed);
        return cluster;
    }
    private ComponentDeploymentService.Request request(Cluster cluster) {
        return new ComponentDeploymentService.Request(cluster.getComponentConfigVersion(), true, List.of(
                new ComponentDeploymentService.Change("traefik", "install", "not_installed", true, Map.of(), false),
                new ComponentDeploymentService.Change("kubemate", "uninstall", "installed", false, Map.of(), false)));
    }
    @Test void submitsOneMixedJobAndRejectsAnotherUntilItFinishes() {
        Cluster cluster = cluster();
        long id = service.start(cluster.getId(), request(cluster));
        assertThat(jobs.findById(id).orElseThrow().getType()).isEqualTo("component_deploy");
        assertThat(steps.findByJobIdOrderByOrder(id)).extracting(JobStep::getStepKey)
                .containsExactly("require-component-cluster-ready", "29-install-helm", "uninstall-component-kubemate",
                        "30-create-namespace", "36-install-traefik");
        assertThat(states.findByClusterIdAndComponentKey(cluster.getId(), "traefik").orElseThrow().getStatus()).isEqualTo("installing");
        assertThat(states.findByClusterIdAndComponentKey(cluster.getId(), "kubemate").orElseThrow().getStatus()).isEqualTo("uninstalling");
        assertThatThrownBy(() -> service.start(cluster.getId(), request(cluster))).isInstanceOf(ActiveInstallerJobException.class);
        assertThat(jobs.count()).isEqualTo(1);
    }

    @Test void uninstallsOnlyOneGroupAndKeepsItsSavedConfigurationForFutureInstall() {
        Cluster cluster = cluster();
        String savedNfs = """
                {"server_address":"10.0.0.10","share_path":"/srv/nfs","worker_mount_path":"/mnt/nfs",
                 "storage_class":"nfs-storage","exports_mode":"managed"}
                """;
        var nfs = components.saveAndFlush(new ClusterComponent(cluster, "nfs", true, savedNfs));
        var installed = new ClusterComponentState(cluster, "nfs");
        installed.markInstalled("1", null);
        states.saveAndFlush(installed);
        // 历史组件配置中的字段可能已过时。操作 NFS 时保留该配置行。
        var storage = components.saveAndFlush(new ClusterComponent(cluster, "storage_observability", true,
                "{\"minio_cpu_request\":\"legacy\"}"));
        var uninstall = new ComponentDeploymentService.Change("nfs", "uninstall", "installed", false, null, false);

        long id = service.start(cluster.getId(), new ComponentDeploymentService.Request(
                cluster.getComponentConfigVersion(), true, List.of(uninstall)));

        var plan = steps.findByJobIdOrderByOrder(id);
        assertThat(plan).extracting(JobStep::getStepKey)
                .containsExactly("require-component-cluster-ready", "29-install-helm", "uninstall-component-nfs");
        var stored = components.findByClusterIdAndComponentKey(cluster.getId(), "nfs").orElseThrow();
        assertThat(stored.getId()).isEqualTo(nfs.getId());
        assertThat(stored.isEnabled()).isFalse();
        assertThat(stored.getConfigJson()).isEqualTo(savedNfs.trim());
        var other = components.findByClusterIdAndComponentKey(cluster.getId(), "storage_observability").orElseThrow();
        assertThat(other.getId()).isEqualTo(storage.getId());
        assertThat(other.isEnabled()).isTrue();
        assertThat(other.getConfigJson()).isEqualTo(storage.getConfigJson());
        assertThat(states.findByClusterIdAndComponentKey(cluster.getId(), "storage_observability")).isEmpty();

        plan.forEach(JobStep::markSuccess);
        steps.saveAllAndFlush(plan);
        componentStates.complete(jobs.findById(id).orElseThrow(), true);
        assertThat(states.findByClusterIdAndComponentKey(cluster.getId(), "nfs").orElseThrow().getStatus()).isEqualTo("not_installed");
        assertThat(states.findByClusterIdAndComponentKey(cluster.getId(), "kubemate").orElseThrow().getStatus()).isEqualTo("installed");
    }

    @Test void reinstallsOnlyOneGroupAndLeavesOtherInstalledGroupsAlone() {
        Cluster cluster = cluster();
        var old = states.findByClusterIdAndComponentKey(cluster.getId(), "traefik").orElseThrow();
        old.markFailed("PREVIOUS_FAILURE", null);
        states.saveAndFlush(old);
        var reinstall = new ComponentDeploymentService.Change("traefik", "reinstall", "failed", true, Map.of(), false);

        long id = service.start(cluster.getId(), new ComponentDeploymentService.Request(
                cluster.getComponentConfigVersion(), true, List.of(reinstall)));

        var plan = steps.findByJobIdOrderByOrder(id);
        assertThat(plan).extracting(JobStep::getStepKey).containsExactly("require-component-cluster-ready",
                "29-install-helm", "uninstall-component-traefik", "30-create-namespace", "36-install-traefik");
        assertThat(states.findByClusterIdAndComponentKey(cluster.getId(), "traefik").orElseThrow().getStatus()).isEqualTo("reinstalling");
        plan.forEach(JobStep::markSuccess);
        steps.saveAllAndFlush(plan);
        componentStates.complete(jobs.findById(id).orElseThrow(), true);
        assertThat(states.findByClusterIdAndComponentKey(cluster.getId(), "traefik").orElseThrow().getStatus()).isEqualTo("installed");
        assertThat(states.findByClusterIdAndComponentKey(cluster.getId(), "kubemate").orElseThrow().getLastJobId()).isNull();
    }
    @Test void missingMediaRollsBackTargetConfigurationAndCreatesNoJob() throws Exception {
        Cluster cluster = cluster();
        Files.delete(Path.of("target/component-deployment-media/kube-media/02.container_runtime/helm-v4.0.0-linux-amd64.tar.gz"));
        assertThatThrownBy(() -> service.start(cluster.getId(), request(cluster))).isInstanceOf(IllegalArgumentException.class);
        assertThat(components.findByClusterIdAndComponentKey(cluster.getId(), "traefik").orElseThrow().isEnabled()).isFalse();
        assertThat(components.findByClusterIdAndComponentKey(cluster.getId(), "kubemate").orElseThrow().isEnabled()).isTrue();
        assertThat(clusters.findById(cluster.getId()).orElseThrow().getComponentConfigVersion()).isEqualTo(cluster.getComponentConfigVersion());
        assertThat(jobs.count()).isZero();
    }
    @Test void rejectsStaleConfigurationAndStateBeforeChangingConfiguration() {
        Cluster cluster = cluster();
        assertThatThrownBy(() -> service.start(cluster.getId(), new ComponentDeploymentService.Request(
                cluster.getComponentConfigVersion() + 1, true, request(cluster).changes()))).hasMessageContaining("组件配置已变化");
        var changed = states.findByClusterIdAndComponentKey(cluster.getId(), "traefik").orElseThrow();
        changed.markFailed("FAILED", null); states.saveAndFlush(changed);
        assertThatThrownBy(() -> service.start(cluster.getId(), request(cluster))).hasMessageContaining("组件状态已变化");
        assertThat(jobs.count()).isZero();
    }
    @Test void rejectsInstalledRedisPasswordChangesWithoutExposingThePassword() {
        Cluster cluster = cluster();
        components.saveAndFlush(new ClusterComponent(cluster, "redis_sentinel", true, "{}"));
        var redis = new ClusterComponentState(cluster, "redis_sentinel");
        redis.markInstalled("1", null); states.saveAndFlush(redis);
        var request = new ComponentDeploymentService.Request(cluster.getComponentConfigVersion(), true, List.of(
                new ComponentDeploymentService.Change("redis_sentinel", "reinstall", "installed", true,
                        Map.of("password", "secret-do-not-expose"), false)));
        assertThatThrownBy(() -> service.start(cluster.getId(), request))
                .isInstanceOf(ClusterComponentService.ComponentConfigurationException.class)
                .hasMessageContaining("不支持").hasMessageNotContaining("secret-do-not-expose");
        assertThat(jobs.count()).isZero();
        assertThat(components.findByClusterIdAndComponentKey(cluster.getId(), "redis_sentinel").orElseThrow().getConfigJson())
                .doesNotContain("secret-do-not-expose");
    }

    @Test void installsAComponentWhoseConfigurationAndStateWereNeverInitialized() {
        Cluster cluster = cluster();
        components.deleteByClusterId(cluster.getId());
        states.deleteAll(states.findByClusterIdOrderByComponentKey(cluster.getId()));
        components.flush(); states.flush();
        var request = new ComponentDeploymentService.Request(cluster.getComponentConfigVersion(), true, List.of(
                new ComponentDeploymentService.Change("traefik", "install", "not_installed", true, Map.of(), false)));

        long id = service.start(cluster.getId(), request);

        assertThat(jobs.findById(id).orElseThrow().getType()).isEqualTo("component_deploy");
        assertThat(components.findByClusterIdAndComponentKey(cluster.getId(), "traefik").orElseThrow().isEnabled()).isTrue();
        assertThat(states.findByClusterIdAndComponentKey(cluster.getId(), "traefik").orElseThrow().getStatus()).isEqualTo("installing");
    }

    @Test void rejectsAnInstalledExpectationWhenTheComponentStateWasNeverInitialized() {
        Cluster cluster = cluster();
        components.deleteByClusterId(cluster.getId());
        states.deleteAll(states.findByClusterIdOrderByComponentKey(cluster.getId()));
        components.flush(); states.flush();
        var request = new ComponentDeploymentService.Request(cluster.getComponentConfigVersion(), true, List.of(
                new ComponentDeploymentService.Change("traefik", "reinstall", "installed", true, Map.of(), false)));

        assertThatThrownBy(() -> service.start(cluster.getId(), request)).hasMessageContaining("组件状态已变化");

        assertThat(jobs.count()).isZero();
        assertThat(components.findByClusterIdAndComponentKey(cluster.getId(), "traefik")).isEmpty();
        assertThat(states.findByClusterIdAndComponentKey(cluster.getId(), "traefik")).isEmpty();
    }

    @Test void malformedInstallPlansRollBackConfigurationBeforeCreatingAnyJob() {
        var unexpected = new InstallStep("install-unexpected", "意外组件", "kubemate_component",
                "primary_control_plane", Path.of("unused.sh"), null, "serial", 1, true,
                List.of(), List.of(), List.of(), "", "prometheus");
        for (InstallPlan malformed : List.of(new InstallPlan(List.of()), new InstallPlan(List.of(unexpected)))) {
            Cluster cluster = cluster();
            org.mockito.Mockito.doReturn(malformed).when(assembler).forExistingCluster(
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(Set.of("traefik")));

            assertThatThrownBy(() -> service.start(cluster.getId(), request(cluster)))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("组件安装计划与确认清单不一致");

            assertThat(jobs.count()).isZero();
            assertThat(components.findByClusterIdAndComponentKey(cluster.getId(), "traefik").orElseThrow().isEnabled()).isFalse();
            assertThat(components.findByClusterIdAndComponentKey(cluster.getId(), "kubemate").orElseThrow().isEnabled()).isTrue();
            assertThat(states.findByClusterIdAndComponentKey(cluster.getId(), "kubemate").orElseThrow().getStatus()).isEqualTo("installed");
        }
    }

    @Test void apiReportsStaleVersionAndStatusAsConflictsWithoutWritingAnything() throws Exception {
        Cluster cluster = cluster();
        var original = request(cluster);
        var staleVersion = new ComponentDeploymentService.Request(cluster.getComponentConfigVersion() + 1, true, original.changes());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                "/api/clusters/{id}/components/deploy", cluster.getId()).contentType("application/json")
                .content(mapper.writeValueAsString(staleVersion)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value("COMPONENT_DEPLOYMENT_STALE"));
        var changed = states.findByClusterIdAndComponentKey(cluster.getId(), "traefik").orElseThrow();
        changed.markFailed("PREVIOUS_FAILURE", null); states.saveAndFlush(changed);
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                "/api/clusters/{id}/components/deploy", cluster.getId()).contentType("application/json")
                .content(mapper.writeValueAsString(original)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value("COMPONENT_DEPLOYMENT_STALE"));
        assertThat(jobs.count()).isZero();
        assertThat(components.findByClusterIdAndComponentKey(cluster.getId(), "traefik").orElseThrow().isEnabled()).isFalse();
        assertThat(components.findByClusterIdAndComponentKey(cluster.getId(), "kubemate").orElseThrow().isEnabled()).isTrue();
        assertThat(clusters.findById(cluster.getId()).orElseThrow().getComponentConfigVersion()).isEqualTo(cluster.getComponentConfigVersion());
    }

    @Test void apiRequiresConfirmationThenAcceptsASingleDeployment() throws Exception {
        Cluster cluster = cluster();
        var body = mapper.valueToTree(request(cluster));
        ((com.fasterxml.jackson.databind.node.ObjectNode) body).remove("confirmed");
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                "/api/clusters/{id}/components/deploy", cluster.getId()).contentType("application/json").content(body.toString()))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isBadRequest());
        assertThat(jobs.count()).isZero();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                "/api/clusters/{id}/components/deploy", cluster.getId()).contentType("application/json")
                .content(mapper.writeValueAsString(request(cluster))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isAccepted())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.status").value("pending"));
        assertThat(jobs.count()).isEqualTo(1);
    }

}
