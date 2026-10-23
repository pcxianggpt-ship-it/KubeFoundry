package io.kubefactory.installer;

import io.kubefactory.cluster.Cluster;
import io.kubefactory.cluster.ClusterComponent;
import io.kubefactory.cluster.ClusterComponentRepository;
import io.kubefactory.cluster.ClusterComponentState;
import io.kubefactory.cluster.ClusterComponentStateRepository;
import io.kubefactory.cluster.ClusterRepository;
import io.kubefactory.cluster.KubemateComponentCatalog;
import io.kubefactory.cluster.Node;
import io.kubefactory.cluster.NodeRepository;
import io.kubefactory.cluster.RedisPasswordService;
import io.kubefactory.job.JobService;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/** Transactional admission boundary for future component plans. */
@Service
public class ComponentInstallService {
    private final ClusterRepository clusters;
    private final ClusterComponentRepository components;
    private final ClusterComponentStateRepository states;
    private final NodeRepository nodes;
    private final JobService jobs;
    private final InstallerAdmission admission;
    private final InstallationSnapshotService snapshots;
    private final InstallPlanAssembler assembler;
    private final InstallPlanFactory plans;
    private final RemoteStepRunner runner;
    private final ClusterSettingsService settings;
    private final ComponentMediaService media;
    private final RedisPasswordService redisPasswords;

    public ComponentInstallService(
            ClusterRepository clusters,
            ClusterComponentRepository components,
            ClusterComponentStateRepository states,
            NodeRepository nodes,
            JobService jobs,
            InstallerAdmission admission,
            InstallationSnapshotService snapshots,
            InstallPlanAssembler assembler,
            InstallPlanFactory plans,
            RemoteStepRunner runner,
            ClusterSettingsService settings,
            ComponentMediaService media,
            RedisPasswordService redisPasswords) {
        this.clusters = clusters;
        this.components = components;
        this.states = states;
        this.nodes = nodes;
        this.jobs = jobs;
        this.admission = admission;
        this.snapshots = snapshots;
        this.assembler = assembler;
        this.plans = plans;
        this.runner = runner;
        this.settings = settings;
        this.media = media;
        this.redisPasswords = redisPasswords;
    }

    public long start(long clusterId) {
        return start(clusterId, null);
    }

    public long start(long clusterId, String selectedGroup) {
        Cluster cluster = clusters.findById(clusterId)
                .orElseThrow(() -> new IllegalArgumentException("集群不存在: " + clusterId));
        if (!cluster.isInstallationLocked() || !"installed".equals(cluster.getStatus())) {
            throw new IllegalStateException("Kubernetes 基础安装完成后才能补装组件");
        }
        List<Node> configuredNodes = InstallationNodes.normalize(nodes.findByClusterIdOrderById(clusterId));
        InstallationGate.requireSuccessfulNodeTests(cluster, configuredNodes);
        long expectedNodeVersion = cluster.getNodeConfigVersion();
        InstallationSnapshotPayload snapshot = snapshots.previewPayload(cluster, configuredNodes);
        Set<String> candidates = installableGroups(snapshot, clusterId);
        if (selectedGroup != null) {
            if (!candidates.contains(selectedGroup)) {
                throw new IllegalStateException("组件组未启用或当前不可安装: " + selectedGroup);
            }
            candidates = Set.of(selectedGroup);
        }
        if (candidates.contains("storage_observability")) MinioInstallationAdmission.requireEnoughWorkers(snapshot);
        if (candidates.contains(RedisPasswordService.GROUP_KEY)) redisPasswords.requireConfiguredPassword(clusterId);
        InstallPlan generated = assembler.forExistingCluster(snapshot, candidates);
        if (generated.steps().isEmpty()) throw new IllegalStateException("没有可补装的 Kubemate 组件组");
        List<InstallStep> guarded = new ArrayList<>();
        guarded.add(readinessStep(media.projectRoot()));
        guarded.addAll(generated.steps());
        InstallPlan plan = media.verifyAndChecksum(new InstallPlan(guarded));
        List<JobService.StepDefinition> definitions = new ArrayList<>();
        InstallStepMetadata.Tracker metadata = InstallStepMetadata.tracker();
        for (int index = 0; index < plan.steps().size(); index++) {
            InstallStep step = plan.steps().get(index);
            List<Node> targets = plans.resolveTargets(step, cluster, configuredNodes);
            if (targets.isEmpty()) {
                throw new IllegalArgumentException("组件安装步骤缺少目标节点: " + step.key());
            }
            List<JobService.NodeOperation> operations = targets.stream()
                    .map(node -> JobService.NodeOperation.withOutcome(node.getId(), jobId -> {
                        InstallationSnapshotPayload.RuntimeConfiguration frozen =
                                snapshot.runtimeSettings().get(node.getId());
                        RuntimeSettings runtimeSettings = frozen == null
                                ? settings.runtimeSettings(cluster, node) : frozen.toRuntimeSettings();
                        return runner.run(jobId, cluster, configuredNodes, node, step, runtimeSettings);
                    }))
                    .toList();
            definitions.add(metadata.definition(step, index + 1, operations));
        }
        return submit(clusterId, snapshot.componentConfigurationVersion(), definitions,
                media.checksums(plan), expectedNodeVersion, snapshot);
    }

    public long submit(
            long clusterId,
            long expectedConfigurationVersion,
            List<JobService.StepDefinition> steps,
            Map<String, String> mediaChecksums) {
        return submit(clusterId, expectedConfigurationVersion, steps, mediaChecksums, null, null);
    }

    private long submit(long clusterId, long expectedConfigurationVersion,
            List<JobService.StepDefinition> steps, Map<String, String> mediaChecksums, Long expectedNodeVersion,
            InstallationSnapshotPayload frozen) {
        return admission.submit(clusterId, () -> {
            Cluster cluster = clusters.findByIdForUpdate(clusterId)
                    .orElseThrow(() -> new IllegalArgumentException("集群不存在: " + clusterId));
            if (cluster.getComponentConfigVersion() != expectedConfigurationVersion) {
                throw new IllegalStateException("组件配置已变化，请重新预检查并生成安装计划");
            }
            Set<String> groupKeys = componentGroupKeys(steps);
            validateSubmission(cluster, groupKeys);
            List<Node> configuredNodes = InstallationNodes.normalize(nodes.findByClusterIdOrderById(clusterId));
            if (expectedNodeVersion != null) {
                if (!cluster.isInstallationLocked() || !"installed".equals(cluster.getStatus())
                        || cluster.getNodeConfigVersion() != expectedNodeVersion) {
                    throw new IllegalStateException("基础集群状态或节点配置已变化，请重新提交组件安装");
                }
                InstallationGate.requireSuccessfulNodeTests(cluster, configuredNodes);
            }
            if (groupKeys.contains("storage_observability")) {
                MinioInstallationAdmission.requireEnoughWorkers(snapshots.previewPayload(cluster, configuredNodes));
            }
            long jobId = jobs.submit(new JobService.JobDefinition(
                    clusterId, ComponentInstallationStateService.JOB_TYPE, List.copyOf(steps)));
            Map<String, String> checksums = mediaChecksums == null ? Map.of() : Map.copyOf(mediaChecksums);
            if (frozen == null) snapshots.capture(jobId, cluster, configuredNodes, checksums);
            else snapshots.capture(jobId, cluster, frozen, checksums);
            return jobId;
        });
    }

    private void validateSubmission(Cluster cluster, Set<String> groupKeys) {
        for (String groupKey : groupKeys) {
            KubemateComponentCatalog.Group definition = KubemateComponentCatalog.find(groupKey);
            if (definition == null || !definition.available()) {
                throw new IllegalArgumentException("组件组不可安装: " + groupKey);
            }
            ClusterComponent component = components.findByClusterIdAndComponentKey(cluster.getId(), groupKey)
                    .orElseThrow(() -> new IllegalStateException("组件组配置不存在: " + groupKey));
            if (!component.isEnabled()) {
                throw new IllegalStateException("组件组未启用: " + groupKey);
            }
            if (RedisPasswordService.GROUP_KEY.equals(groupKey)) redisPasswords.requireConfiguredPassword(cluster.getId());
            ClusterComponentState state = states.findByClusterIdAndComponentKey(cluster.getId(), groupKey)
                    .orElseThrow(() -> new IllegalStateException("组件组状态不存在: " + groupKey));
            if (!ClusterComponentState.NOT_INSTALLED.equals(state.getStatus())
                    && !ClusterComponentState.FAILED.equals(state.getStatus())) {
                throw new IllegalStateException("组件组当前不可安装: " + groupKey);
            }
        }
    }

    private static Set<String> componentGroupKeys(List<JobService.StepDefinition> steps) {
        if (steps == null || steps.isEmpty()) {
            throw new IllegalArgumentException("组件安装任务缺少步骤");
        }
        Set<String> groupKeys = new LinkedHashSet<>();
        for (JobService.StepDefinition step : steps) {
            if (step == null) throw new IllegalArgumentException("组件安装步骤不能为空");
            if (step.componentGroupKey() != null && !step.componentGroupKey().isBlank()) {
                groupKeys.add(step.componentGroupKey());
            }
        }
        if (groupKeys.isEmpty()) throw new IllegalArgumentException("组件安装任务缺少组件组");
        return groupKeys;
    }

    static InstallStep readinessStep(Path projectRoot) {
        return InstallStep.script("require-component-cluster-ready", "验证基础集群实际就绪",
                "kubemate_component", "primary_control_plane",
                projectRoot.resolve("scripts/steps/components/require-component-cluster-ready.sh"),
                "serial", 1, true, List.of(), List.of(), List.of(), "")
                .withType(InstallStep.StepType.MAINTENANCE)
                .withStage(new InstallStage("component_readiness", "验证组件操作前置条件", 1), 1);
    }

    private Set<String> installableGroups(InstallationSnapshotPayload snapshot, long clusterId) {
        Set<String> values = new LinkedHashSet<>();
        for (ClusterComponentState state : states.findByClusterIdOrderByComponentKey(clusterId)) {
            if (ClusterComponentState.NOT_INSTALLED.equals(state.getStatus())
                    || ClusterComponentState.FAILED.equals(state.getStatus())) {
                values.add(state.getComponentKey());
            }
        }
        values.retainAll(snapshot.componentGroups().stream()
                .filter(InstallationSnapshotPayload.ComponentGroup::enabled)
                .map(InstallationSnapshotPayload.ComponentGroup::key)
                .collect(java.util.stream.Collectors.toSet()));
        return values;
    }
}
