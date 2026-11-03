package io.kubefactory.installer;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import io.kubefactory.cluster.*;
import io.kubefactory.cluster.ClusterService.ResourceNotFoundException;
import io.kubefactory.job.Job;
import io.kubefactory.job.JobRepository;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import org.springframework.stereotype.Service;

@Service
public class InstallPreviewService {
    private final ClusterRepository clusters;
    private final NodeRepository nodes;
    private final InstallationSnapshotService snapshots;
    private final InstallationReadinessValidator readiness;
    private final ComponentMediaService media;
    private final PlannedComponentVersions versions;
    private final PrecheckContextRepository prechecks;
    private final JobRepository jobs;
    private final ObjectMapper mapper;

    InstallPreviewService(ClusterRepository clusters, NodeRepository nodes, InstallationSnapshotService snapshots,
            InstallationReadinessValidator readiness, ComponentMediaService media, PlannedComponentVersions versions,
            PrecheckContextRepository prechecks, JobRepository jobs, ObjectMapper mapper) {
        this.clusters = clusters;
        this.nodes = nodes;
        this.snapshots = snapshots;
        this.readiness = readiness;
        this.media = media;
        this.versions = versions;
        this.prechecks = prechecks;
        this.jobs = jobs;
        this.mapper = mapper.copy().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    }

    record Context(Cluster cluster, InstallationSnapshotPayload payload, InstallPlan plan, String fingerprint) { }
    Context context(long clusterId) {
        Cluster cluster = clusters.findById(clusterId).orElseThrow(() -> ResourceNotFoundException.cluster(clusterId));
        List<Node> configured = InstallationNodes.normalize(nodes.findByClusterIdOrderById(clusterId));
        InstallationSnapshotPayload payload = snapshots.previewPayload(cluster, configured);
        InstallPlan plan = readiness.validate(cluster, configured);
        return new Context(cluster, payload, plan, fingerprint(payload, plan));
    }

    String fingerprint(InstallationSnapshotPayload payload, InstallPlan plan) {
        try {
            ObjectNode tree = mapper.valueToTree(payload);
            // 角色是集合，JSON 顺序不能使同一配置在重启后产生不同摘要。
            for (JsonNode node : tree.withArray("nodes")) {
                List<String> roles = new ArrayList<>();
                node.withArray("roles").forEach(role -> roles.add(role.asText()));
                ArrayNode ordered = mapper.createArrayNode();
                roles.stream().sorted().forEach(ordered::add);
                ((ObjectNode) node).set("roles", ordered);
            }
            // 来源快照已有介质摘要时也以当前计划重新核对，避免重复字段改变摘要。
            tree.remove("mediaChecksums");
            tree.remove("selectedSteps");
            Map<String, String> resources = new TreeMap<>(media.checksums(plan));
            if (!payload.mediaChecksums().isEmpty() && !payload.mediaChecksums().equals(resources)) {
                throw stale("实际受理的组件介质与确认内容不一致");
            }
            Map<Path, String> configuredChecksums = new HashMap<>();
            for (InstallStep step : plan.steps()) {
                for (InstallStep.Resource resource : step.resources()) {
                    if (resource.pathKey() == null) continue;
                    for (var runtime : payload.runtimeSettings().entrySet()) {
                        String path = runtime.getValue().paths().get(resource.pathKey());
                        if (path == null || path.isBlank()) throw new IllegalArgumentException("基础介质配置缺失: " + resource.pathKey());
                        Path file = Path.of(path).toAbsolutePath().normalize();
                        resources.put(runtime.getKey() + ":" + resource.pathKey(),
                                configuredChecksums.computeIfAbsent(file, media::configuredChecksum));
                    }
                }
                for (Path script : new Path[]{step.script(), step.verifyScript(), step.recoveryScript()}) {
                    if (script != null) resources.put("script:" + script, media.configuredChecksum(script));
                }
            }
            Map<String, Object> canonical = Map.of("configuration", tree, "media", resources,
                    "steps", plan.steps().stream().map(step -> List.of(step.key(), step.targetScope(), step.type().name())).toList());
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(canonical)));
        } catch (java.io.IOException | NoSuchAlgorithmException exception) {
            throw new IllegalStateException("安装确认摘要生成失败", exception);
        }
    }

    void recordPrecheck(long jobId, String fingerprint) {
        prechecks.save(new PrecheckContext(jobId, fingerprint));
    }

    Job requirePrecheck(long clusterId, String fingerprint) {
        Job latest = jobs.findFirstByClusterIdAndTypeOrderByIdDesc(clusterId, "precheck")
                .orElseThrow(() -> stale("请先完成部署预检查"));
        if (!"success".equals(latest.getStatus()) || prechecks.findById(latest.getId())
                .filter(context -> fingerprint.equals(context.getFingerprint())).isEmpty()) {
            throw stale("预检查未通过或配置/介质已变化，请重新执行预检查");
        }
        return latest;
    }
    List<PlannedComponentVersions.Version> versions(Context context) { return versions.resolve(context.payload(), context.plan()); }
    static InstallConfirmationException stale(String message) { return new InstallConfirmationException(message); }
}
