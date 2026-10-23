package io.kubefactory.installer;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.kubefactory.cluster.*;
import io.kubefactory.job.JobService;
import java.util.*;
import org.springframework.stereotype.Service;

/** 在单一集群锁事务中校验、冻结并受理全部组件变更。 */
@Service
public class ComponentDeploymentService {
    private final ClusterRepository clusters;
    private final ClusterComponentStateRepository states;
    private final ClusterComponentService components;
    private final NodeRepository nodes;
    private final InstallerAdmission admission;
    private final InstallationSnapshotService snapshots;
    private final InstallPlanAssembler assembler;
    private final InstallPlanFactory targets;
    private final ComponentMediaService media;
    private final RemoteStepRunner runner;
    private final JobService jobs;

    public ComponentDeploymentService(ClusterRepository clusters, ClusterComponentStateRepository states,
            ClusterComponentService components, NodeRepository nodes, InstallerAdmission admission,
            InstallationSnapshotService snapshots, InstallPlanAssembler assembler, InstallPlanFactory targets,
            ComponentMediaService media, RemoteStepRunner runner, JobService jobs) {
        this.clusters = clusters; this.states = states; this.components = components; this.nodes = nodes;
        this.admission = admission; this.snapshots = snapshots; this.assembler = assembler;
        this.targets = targets; this.media = media; this.runner = runner; this.jobs = jobs;
    }

    public long start(long clusterId, Request request) {
        validateRequest(request);
        return admission.submit(clusterId, () -> {
            Cluster cluster = clusters.findByIdForUpdate(clusterId)
                    .orElseThrow(() -> new IllegalArgumentException("集群不存在: " + clusterId));
            if (!cluster.isInstallationLocked() || !"installed".equals(cluster.getStatus())) {
                throw new ComponentDeploymentConflictException("Kubernetes 基础安装完成后才能部署组件");
            }
            if (cluster.getComponentConfigVersion() != request.configurationVersion()) {
                throw new ComponentDeploymentConflictException("组件配置已变化，请刷新后重新确认部署");
            }
            for (Change change : request.changes()) {
                // 历史集群可能尚未初始化组件配置和状态，与组件列表的缺省语义保持一致。
                String currentStatus = states.findByClusterIdAndComponentKey(clusterId, change.key())
                        .map(ClusterComponentState::getStatus).orElse(ClusterComponentState.NOT_INSTALLED);
                if (!currentStatus.equals(change.expectedStatus())) {
                    throw new ComponentDeploymentConflictException("组件状态已变化，请刷新后重新确认部署: " + change.key());
                }
                Set<String> allowed = "install".equals(change.action())
                        ? Set.of("not_installed", "failed") : Set.of("installed", "failed");
                if (!allowed.contains(currentStatus)) throw new ComponentDeploymentConflictException("组件当前不可执行该操作: " + change.key());
                if (RedisPasswordService.GROUP_KEY.equals(change.key())
                        && !ClusterComponentState.NOT_INSTALLED.equals(currentStatus) && change.config() != null
                        && change.config().containsKey("password")) {
                    throw new ClusterComponentService.ComponentConfigurationException("REDIS_PASSWORD_CHANGE_UNSUPPORTED",
                            "已安装或安装失败的 Redis 不支持在组件部署中修改密码，请保留现有密码");
                }
            }
            List<Node> configured = InstallationNodes.normalize(nodes.findByClusterIdOrderById(clusterId));
            InstallationGate.requireSuccessfulNodeTests(cluster, configured);
            Set<String> changed = new LinkedHashSet<>();
            request.changes().forEach(change -> changed.add(change.key()));
            components.replaceForDeployment(clusterId, new ClusterComponentService.ComponentsRequest(
                    request.changes().stream().map(change -> new ClusterComponentService.GroupRequest(
                            change.key(), change.enabled(), change.config())).toList()), changed);
            InstallationSnapshotPayload snapshot = snapshots.previewPayload(cluster, configured);
            Set<String> install = new LinkedHashSet<>();
            Set<String> reinstall = new LinkedHashSet<>();
            for (Change change : request.changes()) {
                if (!"uninstall".equals(change.action())) install.add(change.key());
                if ("reinstall".equals(change.action())) reinstall.add(change.key());
            }
            if (install.contains("storage_observability")) MinioInstallationAdmission.requireEnoughWorkers(snapshot);
            List<InstallStep> planSteps = new ArrayList<>();
            var root = media.projectRoot();
            planSteps.add(ComponentInstallService.readinessStep(root));
            planSteps.add(new InstallStep("29-install-helm", "准备组件管理工具", "kubemate_component",
                    "primary_control_plane", root.resolve("scripts/steps/phase3_ecosystem/29-install-helm.sh"),
                    null, "serial", 1, true, List.of(media.helmResource(snapshot)), List.of(), List.of(), "", null)
                    .withStage(new InstallStage("component_management_tools", "准备组件管理工具", 2), 1));
            int removalOrder = 0;
            for (Change change : request.changes()) {
                if ("install".equals(change.action())) continue;
                planSteps.add(new InstallStep("uninstall-component-" + change.key(),
                        "卸载" + KubemateComponentCatalog.find(change.key()).name(), "kubemate_component",
                        "primary_control_plane", root.resolve("scripts/steps/components/uninstall-component.sh"),
                        null, "serial", 1, true, List.of(), List.of(new InstallStep.Argument(change.key(), null),
                                new InstallStep.Argument(change.clearData() ? "clear" : "retain", null)), List.of(), "", change.key())
                        .withType(InstallStep.StepType.MAINTENANCE)
                        .withVerification(root.resolve("scripts/verify/components/verify-uninstall-component.sh"))
                        .withStage(new InstallStage("component_removal", "卸载组件", 3), ++removalOrder));
            }
            if (!install.isEmpty()) {
                List<InstallStep> installationSteps = assembler.forExistingCluster(snapshot, install).steps().stream()
                        .filter(step -> !"29-install-helm".equals(step.key())).toList();
                Set<String> plannedGroups = new LinkedHashSet<>();
                installationSteps.stream().map(InstallStep::componentGroupKey).filter(Objects::nonNull)
                        .forEach(plannedGroups::add);
                if (!plannedGroups.equals(install)) {
                    throw new IllegalStateException("组件安装计划与确认清单不一致，请重新生成部署计划");
                }
                for (InstallStep step : installationSteps) {
                    planSteps.add(reinstall.contains(step.componentGroupKey())
                            ? step.withType(InstallStep.StepType.MAINTENANCE) : step);
                }
            }
            InstallPlan plan = media.verifyAndChecksum(new InstallPlan(planSteps));
            List<JobService.StepDefinition> definitions = new ArrayList<>();
            InstallStepMetadata.Tracker metadata = InstallStepMetadata.tracker();
            for (int index = 0; index < plan.steps().size(); index++) {
                InstallStep step = plan.steps().get(index);
                List<Node> selected = targets.resolveTargets(step, cluster, configured);
                if (selected.isEmpty()) throw new IllegalArgumentException("组件步骤缺少目标节点: " + step.key());
                List<JobService.NodeOperation> operations = selected.stream().map(node ->
                        JobService.NodeOperation.withOutcome(node.getId(), jobId -> runner.run(jobId, cluster,
                                configured, node, step, snapshot.runtimeSettings().get(node.getId()).toRuntimeSettings())))
                        .toList();
                definitions.add(metadata.definition(step, index + 1, operations));
            }
            long jobId = jobs.submit(new JobService.JobDefinition(clusterId,
                    ComponentInstallationStateService.DEPLOY_JOB_TYPE, definitions));
            snapshots.capture(jobId, cluster, snapshot, media.checksums(plan));
            return jobId;
        });
    }

    static void validateRequest(Request request) {
        if (request == null || !Boolean.TRUE.equals(request.confirmed())) throw new IllegalArgumentException("请确认本次组件部署清单");
        if (request.configurationVersion() == null || request.configurationVersion() < 0 || request.changes() == null || request.changes().isEmpty()) {
            throw new IllegalArgumentException("组件部署清单不能为空且必须提供配置版本");
        }
        Set<String> keys = new HashSet<>();
        for (Change change : request.changes()) {
            if (change == null || change.key() == null || KubemateComponentCatalog.find(change.key()) == null
                    || !KubemateComponentCatalog.find(change.key()).available()) throw new IllegalArgumentException("未知或不可用组件组");
            if (!keys.add(change.key())) throw new IllegalArgumentException("组件部署清单存在重复组件组: " + change.key());
            if (change.action() == null || !Set.of("install", "uninstall", "reinstall").contains(change.action())) {
                throw new IllegalArgumentException("未知组件部署操作");
            }
            if (change.expectedStatus() == null || !Set.of("installed", "not_installed", "failed").contains(change.expectedStatus())) {
                throw new IllegalArgumentException("组件部署必须提供有效的预期状态");
            }
            if (change.enabled() == null || change.enabled() != !"uninstall".equals(change.action())) throw new IllegalArgumentException("组件启用状态与部署操作不一致");
            if (change.clearData() && ("install".equals(change.action()) || Set.of("nfs", "prometheus").contains(change.key()))) {
                throw new IllegalArgumentException("该操作不支持清除数据，请保留数据部署");
            }
        }
    }

    public record Request(@JsonProperty("configuration_version") Long configurationVersion, Boolean confirmed, List<Change> changes) { }
    public record Change(String key, String action, @JsonProperty("expected_status") String expectedStatus,
            Boolean enabled, Map<String, Object> config, @JsonProperty("clear_data") boolean clearData) { }
}
