package io.kubefactory.installer;

import io.kubefactory.cluster.Cluster;
import io.kubefactory.cluster.ClusterRepository;
import io.kubefactory.cluster.ClusterService.ResourceNotFoundException;
import io.kubefactory.cluster.Node;
import io.kubefactory.cluster.NodeRepository;
import io.kubefactory.job.JobService;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class InstallService {

    private final ClusterRepository clusters;
    private final NodeRepository nodes;
    private final JobService jobService;
    private final InstallPlanFactory plans;
    private final InstallPlanAssembler assembler;
    private final RemoteStepRunner runner;
    private final ClusterSettingsService settings;
    private final InstallerAdmission admission;
    private final InstallationSnapshotService snapshots;
    private final ComponentMediaService media;
    private final InstallationReadinessValidator readiness;

    @Autowired
    public InstallService(
            ClusterRepository clusters,
            NodeRepository nodes,
            JobService jobService,
            InstallPlanFactory plans,
            InstallPlanAssembler assembler,
            RemoteStepRunner runner,
            ClusterSettingsService settings,
            InstallerAdmission admission,
            InstallationSnapshotService snapshots,
            ComponentMediaService media,
            InstallationReadinessValidator readiness) {
        this.clusters = clusters;
        this.nodes = nodes;
        this.jobService = jobService;
        this.plans = plans;
        this.assembler = assembler;
        this.runner = runner;
        this.settings = settings;
        this.admission = admission;
        this.snapshots = snapshots;
        this.media = media;
        this.readiness = readiness;
    }

    public InstallService(
            ClusterRepository clusters,
            NodeRepository nodes,
            JobService jobService,
            InstallPlanFactory plans,
            RemoteStepRunner runner,
            ClusterSettingsService settings,
            InstallerAdmission admission,
            InstallationSnapshotService snapshots) {
        this(clusters, nodes, jobService, plans, null, runner, settings, admission, snapshots, null, null);
    }

    public long start(long clusterId) {
        return start(clusterId, null);
    }

    public long start(long clusterId, List<String> selectedSteps) {
        Cluster cluster = clusters.findById(clusterId)
                .orElseThrow(() -> ResourceNotFoundException.cluster(clusterId));
        List<Node> configuredNodes = InstallationNodes.normalize(
                nodes.findByClusterIdOrderById(clusterId));
        InstallationSnapshotPayload plannedSnapshot = assembler == null
                ? null : snapshots.previewPayload(cluster, configuredNodes);
        if (plannedSnapshot != null) MinioInstallationAdmission.requireEnoughWorkers(plannedSnapshot);
        InstallPlan plan;
        if (readiness != null) {
            plan = readiness.validate(cluster, configuredNodes);
        } else {
            ClusterTopologyValidator.requireValid(configuredNodes, cluster.getImageRegistryType());
            InstallationGate.requireSuccessfulNodeTests(cluster, configuredNodes);
            InstallPlan generatedPlan = assembler == null
                    ? plans.create()
                    : assembler.forNewCluster(plannedSnapshot);
            plan = media == null ? generatedPlan : media.verifyAndChecksum(generatedPlan);
        }
        InstallPlan executionPlan = plan.select(selectedSteps);
        List<String> frozenSteps = executionPlan.steps().stream().map(InstallStep::key).toList();
        List<JobService.StepDefinition> definitions = new ArrayList<>();
        InstallStepMetadata.Tracker metadata = InstallStepMetadata.tracker();
        for (int index = 0; index < executionPlan.steps().size(); index++) {
            InstallStep step = executionPlan.steps().get(index);
            List<Node> targets = plans.resolveTargets(step, cluster, configuredNodes);
            if (readiness == null && targets.isEmpty() && List.of("primary_control_plane", "registry", "nfs_server")
                    .contains(step.targetScope())) {
                throw new IllegalArgumentException("安装步骤缺少目标节点: " + step.key());
            }
            List<JobService.NodeOperation> operations = targets.stream()
                    .map(node -> JobService.NodeOperation.withOutcome(node.getId(), jobId -> {
                        InstallationSnapshotPayload.RuntimeConfiguration frozen = plannedSnapshot == null
                                ? null : plannedSnapshot.runtimeSettings().get(node.getId());
                        RuntimeSettings runtimeSettings = frozen == null
                                ? (settings == null ? null : settings.runtimeSettings(cluster, node))
                                : frozen.toRuntimeSettings();
                        return runtimeSettings == null
                                ? runner.run(jobId, cluster, configuredNodes, node, step)
                                : runner.run(jobId, cluster, configuredNodes, node, step, runtimeSettings);
                    }))
                    .toList();
            definitions.add(metadata.definition(step, index + 1, operations));
        }
        return admission.submit(clusterId, () -> {
            Cluster admittedCluster = clusters.findById(clusterId)
                    .orElseThrow(() -> ResourceNotFoundException.cluster(clusterId));
            if (assembler != null) {
                if (admittedCluster.getComponentConfigVersion()
                        != plannedSnapshot.componentConfigurationVersion()) {
                    throw new IllegalStateException("组件配置已变化，请重新生成安装计划");
                }
                List<Node> admittedNodes = InstallationNodes.normalize(nodes.findByClusterIdOrderById(clusterId));
                MinioInstallationAdmission.requireEnoughWorkers(snapshots.previewPayload(admittedCluster, admittedNodes));
            }
            admittedCluster.markInstallationStarted();
            clusters.save(admittedCluster);
            long jobId = jobService.submit(new JobService.JobDefinition(clusterId, "install", definitions));
            if (selectedSteps != null) {
                snapshots.capture(jobId, admittedCluster, configuredNodes,
                        media == null ? java.util.Map.of() : media.checksums(plan), frozenSteps);
            } else if (media == null) {
                snapshots.capture(jobId, admittedCluster, configuredNodes);
            } else {
                snapshots.capture(jobId, admittedCluster, configuredNodes, media.checksums(plan));
            }
            return jobId;
        });
    }

    public InstallPlan preview(long clusterId) {
        Cluster cluster = clusters.findById(clusterId)
                .orElseThrow(() -> ResourceNotFoundException.cluster(clusterId));
        List<Node> configuredNodes = InstallationNodes.normalize(nodes.findByClusterIdOrderById(clusterId));
        return assembler == null ? plans.create()
                : assembler.forNewCluster(snapshots.previewPayload(cluster, configuredNodes));
    }
}
