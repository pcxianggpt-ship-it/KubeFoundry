package io.kubefactory.installer;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.kubefactory.cluster.Cluster;
import io.kubefactory.cluster.ClusterComponent;
import io.kubefactory.cluster.ClusterComponentRepository;
import io.kubefactory.cluster.Node;
import io.kubefactory.cluster.MinioComponentConfiguration;
import io.kubefactory.cluster.RedisPasswordService;
import io.kubefactory.job.Job;
import io.kubefactory.job.JobRepository;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class InstallationSnapshotService {

    private final InstallationSnapshotRepository snapshots;
    private final JobRepository jobs;
    private final ClusterComponentRepository components;
    private final ObjectMapper mapper;
    private final ClusterSettingsService settings;

    @Autowired
    public InstallationSnapshotService(
            InstallationSnapshotRepository snapshots,
            JobRepository jobs,
            ClusterComponentRepository components,
            ObjectMapper mapper,
            ClusterSettingsService settings) {
        this.snapshots = snapshots;
        this.jobs = jobs;
        this.components = components;
        this.mapper = mapper;
        this.settings = settings;
    }

    InstallationSnapshotService(
            InstallationSnapshotRepository snapshots,
            JobRepository jobs,
            ClusterComponentRepository components,
            ObjectMapper mapper) {
        this(snapshots, jobs, components, mapper, null);
    }

    @Transactional
    public void capture(long jobId, Cluster cluster, List<Node> nodes) {
        capture(jobId, cluster, nodes, java.util.Map.of());
    }

    @Transactional
    public void capture(long jobId, Cluster cluster, List<Node> nodes, java.util.Map<String, String> mediaChecksums) {
        capture(jobId, cluster, nodes, mediaChecksums, List.of());
    }

    @Transactional
    public void capture(long jobId, Cluster cluster, List<Node> nodes,
            Map<String, String> mediaChecksums, List<String> selectedSteps) {
        InstallationSnapshotPayload payload = withRuntimeSettings(
                InstallationSnapshotPayload.capture(
                        cluster, nodes, componentGroups(cluster.getId()), mediaChecksums),
                cluster, nodes, true).withSelectedSteps(selectedSteps);
        savePayload(jobId, cluster, payload);
    }

    /** 组件计划和快照使用同一份配置，避免准入时再次计算运行参数。 */
    @Transactional
    public void capture(long jobId, Cluster cluster, InstallationSnapshotPayload frozen,
            Map<String, String> mediaChecksums) {
        if (frozen == null || frozen.clusterId() != cluster.getId()
                || frozen.componentConfigurationVersion() != cluster.getComponentConfigVersion()) {
            throw new IllegalStateException("组件计划快照与当前集群配置不匹配");
        }
        InstallationSnapshotPayload payload = new InstallationSnapshotPayload(
                frozen.clusterId(), frozen.clusterName(), frozen.kubernetesVersion(), frozen.kubernetesWorkDir(),
                frozen.imageRegistryType(), frozen.nodes(), frozen.componentConfigurationVersion(),
                frozen.componentGroups(), frozen.componentPlanVersion(), mediaChecksums,
                frozen.clusterConfiguration(), frozen.runtimeSettings(), frozen.selectedSteps());
        savePayload(jobId, cluster, payload);
    }

    private void savePayload(long jobId, Cluster cluster, InstallationSnapshotPayload payload) {
        Job job = jobs.findById(jobId)
                .orElseThrow(() -> new IllegalArgumentException("安装任务不存在: " + jobId));
        if (!ComponentInstallationStateService.supportsJobType(job.getType())) {
            throw new IllegalArgumentException("只能为安装或组件操作任务创建配置快照");
        }
        if (!job.getCluster().getId().equals(cluster.getId())) {
            throw new IllegalArgumentException("安装快照所属集群不匹配");
        }
        try {
            snapshots.save(new InstallationSnapshot(job, cluster, mapper.writeValueAsString(payload)));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("安装配置快照序列化失败", exception);
        }
    }

    private List<InstallationSnapshotPayload.ComponentGroup> componentGroups(long clusterId) {
        return components.findByClusterIdOrderByComponentKey(clusterId).stream()
                .map(component -> new InstallationSnapshotPayload.ComponentGroup(
                        component.getComponentKey(), component.isEnabled(), parseConfig(component)))
                .toList();
    }

    @Transactional(readOnly = true)
    public InstallationSnapshotPayload previewPayload(Cluster cluster, List<Node> nodes) {
        return previewPayload(cluster, nodes, true);
    }

    @Transactional(readOnly = true)
    public InstallationSnapshotPayload previewPayload(Cluster cluster, List<Node> nodes, boolean includeMinioSettings) {
        if (cluster == null || cluster.getId() == null) {
            throw new IllegalArgumentException("安装计划缺少集群");
        }
        return withRuntimeSettings(InstallationSnapshotPayload.capture(
                cluster, nodes, componentGroups(cluster.getId()), java.util.Map.of()), cluster, nodes, includeMinioSettings);
    }

    private InstallationSnapshotPayload withRuntimeSettings(
            InstallationSnapshotPayload payload, Cluster cluster, List<Node> nodes, boolean includeMinioSettings) {
        if (settings == null) return payload;
        Map<String, String> minio = payload.componentGroups().stream()
                .filter(group -> includeMinioSettings && MinioComponentConfiguration.GROUP_KEY.equals(group.key()) && group.enabled())
                .findFirst()
                .map(group -> MinioComponentConfiguration.environment(group.config()))
                .orElse(Map.of());
        Map<Long, InstallationSnapshotPayload.RuntimeConfiguration> values = new TreeMap<>();
        for (Node node : InstallationNodes.normalize(nodes)) {
            RuntimeSettings base = settings.runtimeSettings(cluster, node);
            Map<String, String> env = new LinkedHashMap<>(base.env());
            env.putAll(minio);
            values.put(node.getId(), InstallationSnapshotPayload.RuntimeConfiguration.from(
                    new RuntimeSettings(base.paths(), env, base.advanced())));
        }
        return payload.withRuntimeSettings(values);
    }

    @Transactional(readOnly = true)
    public InstallationSnapshotPayload payloadForJob(long jobId) {
        InstallationSnapshot snapshot = snapshots.findByJobId(jobId)
                .orElseThrow(() -> new InstallResumeException(
                        "RESUME_SNAPSHOT_MISMATCH", "来源任务没有完整安装快照"));
        return readPayload(snapshot);
    }

    @Transactional
    public void copyForResume(long sourceJobId, long targetJobId) {
        InstallationSnapshot source = snapshots.findByJobId(sourceJobId)
                .orElseThrow(() -> new InstallResumeException(
                        "RESUME_SNAPSHOT_MISMATCH", "来源任务没有完整安装快照"));
        Job target = jobs.findById(targetJobId)
                .orElseThrow(() -> new IllegalArgumentException("续跑任务不存在: " + targetJobId));
        if (!source.getCluster().getId().equals(target.getCluster().getId())) {
            throw new InstallResumeException(
                    "RESUME_SOURCE_NOT_SUPPORTED", "来源任务不属于当前集群");
        }
        snapshots.save(new InstallationSnapshot(
                target, target.getCluster(), source.getSnapshotJson()));
    }

    private java.util.Map<String, Object> parseConfig(ClusterComponent component) {
        try {
            Map<String, Object> config = mapper.readValue(component.getConfigJson(), new TypeReference<java.util.Map<String, Object>>() { });
            return RedisPasswordService.GROUP_KEY.equals(component.getComponentKey())
                    ? Map.of() : config;
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("组件配置无法写入安装快照: " + component.getComponentKey(), exception);
        }
    }

    @Transactional(readOnly = true)
    public InstallationSnapshotPayload latestInstallPayload(long clusterId) {
        return latestInstallContext(clusterId).payload();
    }

    @Transactional(readOnly = true)
    public LatestInstallContext latestInstallContext(long clusterId) {
        InstallationSnapshot snapshot = snapshots
                .findTopByCluster_IdAndJob_TypeOrderByIdDesc(clusterId, "install")
                .orElseThrow(() -> new IllegalArgumentException("集群没有可用于远程重置的安装快照"));
        InstallationSnapshotPayload installPayload = readPayload(snapshot);
        Map<String, String> mediaChecksums = new LinkedHashMap<>();
        List<InstallationSnapshot> componentSnapshots = new java.util.ArrayList<>(snapshots
                .findByCluster_IdAndJob_TypeAndJob_StatusOrderByIdDesc(
                        clusterId, ComponentInstallationStateService.JOB_TYPE, "success"));
        componentSnapshots.addAll(snapshots.findByCluster_IdAndJob_TypeAndJob_StatusOrderByIdDesc(
                clusterId, ComponentInstallationStateService.REINSTALL_JOB_TYPE, "success"));
        componentSnapshots.addAll(snapshots.findByCluster_IdAndJob_TypeAndJob_StatusOrderByIdDesc(
                clusterId, ComponentInstallationStateService.DEPLOY_JOB_TYPE, "success"));
        componentSnapshots.sort(java.util.Comparator.comparing(InstallationSnapshot::getId).reversed());
        for (InstallationSnapshot componentSnapshot : componentSnapshots) {
            readPayload(componentSnapshot).mediaChecksums()
                    .forEach(mediaChecksums::putIfAbsent);
        }
        installPayload.mediaChecksums().forEach(mediaChecksums::putIfAbsent);
        InstallationSnapshotPayload payload = new InstallationSnapshotPayload(
                installPayload.clusterId(),
                installPayload.clusterName(),
                installPayload.kubernetesVersion(),
                installPayload.kubernetesWorkDir(),
                installPayload.imageRegistryType(),
                installPayload.nodes(),
                installPayload.componentConfigurationVersion(),
                installPayload.componentGroups(),
                installPayload.componentPlanVersion(),
                mediaChecksums,
                installPayload.clusterConfiguration(),
                installPayload.runtimeSettings(), installPayload.selectedSteps());
        return new LatestInstallContext(payload, snapshot.getJob().getId(), snapshot.getJob().getStatus());
    }

    public record LatestInstallContext(InstallationSnapshotPayload payload, long jobId, String jobStatus) { }

    private InstallationSnapshotPayload readPayload(InstallationSnapshot snapshot) {
        try {
            return mapper.readValue(snapshot.getSnapshotJson(), InstallationSnapshotPayload.class);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("安装配置快照无法读取", exception);
        }
    }
}
