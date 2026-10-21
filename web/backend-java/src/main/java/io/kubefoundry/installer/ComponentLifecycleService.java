package io.kubefoundry.installer;

import io.kubefoundry.cluster.Cluster;
import io.kubefoundry.cluster.ClusterComponentRepository;
import io.kubefoundry.cluster.ClusterComponentState;
import io.kubefoundry.cluster.ClusterComponentStateRepository;
import io.kubefoundry.cluster.ClusterRepository;
import io.kubefoundry.cluster.KubemateComponentCatalog;
import io.kubefoundry.cluster.Node;
import io.kubefoundry.cluster.NodeRepository;
import io.kubefoundry.cluster.RedisPasswordService;
import io.kubefoundry.job.JobService;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/** 单组件操作共用集群准入锁，并冻结实际执行配置。 */
@Service
public class ComponentLifecycleService {
    private final ClusterRepository clusters;
    private final ClusterComponentRepository components;
    private final ClusterComponentStateRepository states;
    private final NodeRepository nodes;
    private final ComponentInstallService installs;
    private final InstallerAdmission admission;
    private final InstallationSnapshotService snapshots;
    private final InstallPlanAssembler assembler;
    private final InstallPlanFactory targets;
    private final ComponentMediaService media;
    private final RemoteStepRunner runner;
    private final JobService jobs;
    private final RedisPasswordService redisPasswords;

    public ComponentLifecycleService(ClusterRepository clusters, ClusterComponentRepository components,
            ClusterComponentStateRepository states, NodeRepository nodes, ComponentInstallService installs,
            InstallerAdmission admission, InstallationSnapshotService snapshots, InstallPlanAssembler assembler,
            InstallPlanFactory targets, ComponentMediaService media, RemoteStepRunner runner, JobService jobs,
            RedisPasswordService redisPasswords) {
        this.clusters = clusters;
        this.components = components;
        this.states = states;
        this.nodes = nodes;
        this.installs = installs;
        this.admission = admission;
        this.snapshots = snapshots;
        this.assembler = assembler;
        this.targets = targets;
        this.media = media;
        this.runner = runner;
        this.jobs = jobs;
        this.redisPasswords = redisPasswords;
    }

    public long start(long clusterId, String groupKey, String action, String confirmation, boolean clearData) {
        KubemateComponentCatalog.Group group = KubemateComponentCatalog.find(groupKey);
        if (group == null || !group.available()) throw new IllegalArgumentException("未知或不可用的内置组件组: " + groupKey);
        if (!groupKey.equals(confirmation)) throw new IllegalArgumentException("请准确输入组件组标识进行确认: " + groupKey);
        if (!Set.of("install", "uninstall", "reinstall").contains(action)) throw new IllegalArgumentException("未知组件操作");
        if ("install".equals(action)) {
            if (clearData) throw new IllegalArgumentException("加装组件不能清除持久化数据");
            return installs.start(clusterId, groupKey);
        }
        if (clearData && Set.of("nfs", "prometheus").contains(groupKey)) {
            throw new IllegalArgumentException("该组件缺少本地目录的独占归属记录，暂不支持清除数据；请保留数据卸载或重装");
        }
        Cluster cluster = requireCluster(clusterId);
        requireReady(cluster);
        requireRemovable(clusterId, groupKey);
        List<Node> configured = InstallationNodes.normalize(nodes.findByClusterIdOrderById(clusterId));
        InstallationGate.requireSuccessfulNodeTests(cluster, configured);
        InstallationSnapshotPayload snapshot = snapshots.previewPayload(cluster, configured);
        long nodeConfigurationVersion = cluster.getNodeConfigVersion();
        List<InstallStep> steps = new ArrayList<>();
        Path root = media.projectRoot();
        steps.add(ComponentInstallService.readinessStep(root));
        InstallStep helm = new InstallStep("29-install-helm", "准备组件管理工具", "kubemate_component",
                "primary_control_plane", root.resolve("scripts/steps/phase3_ecosystem/29-install-helm.sh"),
                null, "serial", 1, true, List.of(media.helmResource(snapshot)), List.of(), List.of(), "", null)
                .withStage(new InstallStage("component_management_tools", "准备组件管理工具", 2), 1);
        InstallPlan helmPlan = media.verifyAndChecksum(new InstallPlan(List.of(helm)));
        steps.addAll(helmPlan.steps());
        steps.add(new InstallStep("uninstall-component-" + groupKey, "卸载" + group.name(),
                "kubemate_component", "primary_control_plane",
                root.resolve("scripts/steps/components/uninstall-component.sh"), null, "serial", 1, true,
                List.of(), List.of(new InstallStep.Argument(groupKey, null),
                        new InstallStep.Argument(clearData ? "clear" : "retain", null)), List.of(), "", groupKey)
                .withType(InstallStep.StepType.MAINTENANCE)
                .withVerification(root.resolve("scripts/verify/components/verify-uninstall-component.sh"))
                .withStage(new InstallStage("component_removal", "卸载组件", 3), 1));
        InstallPlan installPlan = new InstallPlan(List.of());
        if ("reinstall".equals(action)) {
            if (!components.findByClusterIdAndComponentKey(clusterId, groupKey).orElseThrow().isEnabled()) {
                throw new IllegalStateException("重装组件需要保留已启用的配置: " + groupKey);
            }
            if ("storage_observability".equals(groupKey)) MinioInstallationAdmission.requireEnoughWorkers(snapshot);
            if (RedisPasswordService.GROUP_KEY.equals(groupKey)) redisPasswords.requireConfiguredPassword(clusterId);
            installPlan = media.verifyAndChecksum(assembler.forExistingCluster(snapshot, Set.of(groupKey)));
            steps.addAll(reinstallSteps(installPlan, groupKey));
        }
        List<JobService.StepDefinition> definitions = definitions(cluster, configured, snapshot, steps);
        Map<String, String> checksums = new java.util.LinkedHashMap<>(media.checksums(helmPlan));
        checksums.putAll(media.checksums(installPlan));
        return admission.submit(clusterId, () -> {
            Cluster admitted = requireCluster(clusterId);
            requireReady(admitted);
            if (admitted.getComponentConfigVersion() != snapshot.componentConfigurationVersion()
                    || admitted.getNodeConfigVersion() != nodeConfigurationVersion) {
                throw new IllegalStateException("组件或节点配置已变化，请重新提交组件操作");
            }
            requireRemovable(clusterId, groupKey);
            InstallationGate.requireSuccessfulNodeTests(admitted,
                    InstallationNodes.normalize(nodes.findByClusterIdOrderById(clusterId)));
            String jobType = "uninstall".equals(action) ? ComponentInstallationStateService.UNINSTALL_JOB_TYPE
                    : ComponentInstallationStateService.REINSTALL_JOB_TYPE;
            long jobId = jobs.submit(new JobService.JobDefinition(clusterId, jobType, definitions));
            snapshots.capture(jobId, admitted, snapshot, checksums);
            return jobId;
        });
    }

    static List<InstallStep> reinstallSteps(InstallPlan plan, String groupKey) {
        // 只强制重装所选组件；命名空间、OpenEBS 等共享依赖仍按预验证结果幂等复用。
        return plan.steps().stream().filter(step -> !"29-install-helm".equals(step.key()))
                .map(step -> groupKey.equals(step.componentGroupKey())
                        ? step.withType(InstallStep.StepType.MAINTENANCE) : step)
                .toList();
    }

    private List<JobService.StepDefinition> definitions(Cluster cluster, List<Node> configured,
            InstallationSnapshotPayload snapshot, List<InstallStep> steps) {
        List<JobService.StepDefinition> result = new ArrayList<>();
        InstallStepMetadata.Tracker metadata = InstallStepMetadata.tracker();
        for (int index = 0; index < steps.size(); index++) {
            InstallStep step = steps.get(index);
            List<Node> selected = targets.resolveTargets(step, cluster, configured);
            if (selected.isEmpty()) throw new IllegalArgumentException("组件步骤缺少目标节点: " + step.key());
            List<JobService.NodeOperation> operations = selected.stream()
                    .map(node -> JobService.NodeOperation.withOutcome(node.getId(), jobId -> runner.run(
                            jobId, cluster, configured, node, step,
                            snapshot.runtimeSettings().get(node.getId()).toRuntimeSettings())))
                    .toList();
            result.add(metadata.definition(step, index + 1, operations));
        }
        return result;
    }

    private Cluster requireCluster(long clusterId) {
        return clusters.findById(clusterId).orElseThrow(() -> new IllegalArgumentException("集群不存在: " + clusterId));
    }

    private static void requireReady(Cluster cluster) {
        if (!cluster.isInstallationLocked() || !"installed".equals(cluster.getStatus())) {
            throw new IllegalStateException("Kubernetes 基础安装完成且就绪后才能操作组件");
        }
    }

    private void requireRemovable(long clusterId, String groupKey) {
        ClusterComponentState state = states.findByClusterIdAndComponentKey(clusterId, groupKey)
                .orElseThrow(() -> new IllegalStateException("组件尚未安装: " + groupKey));
        if (!Set.of(ClusterComponentState.INSTALLED, ClusterComponentState.FAILED).contains(state.getStatus())) {
            throw new IllegalStateException("组件组当前不可卸载或重装: " + groupKey);
        }
    }
}
