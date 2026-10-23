package io.kubefactory.installer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.*;
import io.kubefactory.cluster.*;
import io.kubefactory.job.Job;
import io.kubefactory.job.JobRepository;
import io.kubefactory.ssh.SshService;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/** 终态前只读采集；历史页面始终读取保存的结果，不查询当前集群冒充历史版本。 */
@Service
public class JobComponentVersionService {
    static final String NODE_COMMAND = """
            printf '__KF_KUBE__'; kubelet --version 2>/dev/null || true
            printf '\\n__KF_RUNTIME__'; containerd --version 2>/dev/null || true
            printf '\\n'
            """;
    static final String WORKLOAD_COMMAND = """
            KUBECONFIG=/etc/kubernetes/admin.conf timeout 30s kubectl --request-timeout=20s get pods -A -o go-template='{{range .items}}{{$pod := .}}{{range .status.containerStatuses}}__KF_POD__{{$pod.metadata.namespace}}|{{$pod.metadata.name}}|{{.name}}|{{.image}}|{{.imageID}}{{"\\n"}}{{end}}{{end}}' 2>/dev/null || true
            printf '__KF_HELM__'; KUBECONFIG=/etc/kubernetes/admin.conf timeout 20s helm list -A -o json 2>/dev/null || printf '[]'
            printf '\\n'
            """;
    public record Row(String key, String name, String target, String planned, String actual,
                      String reference, String status, String source, String detail) { }
    public record Report(boolean available, List<Row> items, LocalDateTime collectedAt, String message) { }
    private final JobComponentVersionRepository reports;
    private final InstallConfirmationRepository confirmations;
    private final InstallationSnapshotService snapshots;
    private final NodeRepository nodes;
    private final JobRepository jobs;
    private final ClusterRepository clusters;
    private final RemoteSessionProvider sessions;
    private final SshService ssh;
    private final ObjectMapper mapper;

    JobComponentVersionService(JobComponentVersionRepository reports, InstallConfirmationRepository confirmations,
            InstallationSnapshotService snapshots, NodeRepository nodes, JobRepository jobs, ClusterRepository clusters,
            RemoteSessionProvider sessions, SshService ssh, ObjectMapper mapper) {
        this.reports = reports;
        this.confirmations = confirmations;
        this.snapshots = snapshots;
        this.nodes = nodes;
        this.jobs = jobs;
        this.clusters = clusters;
        this.sessions = sessions;
        this.ssh = ssh;
        this.mapper = mapper;
    }

    public Report report(long jobId) {
        jobs.findById(jobId).orElseThrow(() -> new io.kubefactory.job.JobNotFoundException(jobId));
        return reports.findById(jobId).map(value -> {
            try { return new Report(true, mapper.readValue(value.getRowsJson(), new TypeReference<List<Row>>() { }),
                    value.getCollectedAt(), value.getMessage()); }
            catch (java.io.IOException exception) { throw new IllegalStateException("组件版本报告无法读取"); }
        }).orElseGet(() -> new Report(false, List.of(), null, "该历史任务未采集组件版本"));
    }

    public void collect(Job job) {
        if (!"install".equals(job.getType())) return;
        String planned = confirmations.findByJobId(job.getId()).map(InstallConfirmation::getVersionsJson)
                .orElseGet(() -> job.getSourceJob() == null ? null : reports.findById(job.getSourceJob().getId())
                        .map(JobComponentVersions::getPlannedJson).orElse(null));
        if (planned == null) return;
        List<Row> rows = new ArrayList<>();
        String message = "实际检测结果；版本不一致或未检测项请按节点核查";
        try {
            List<PlannedComponentVersions.Version> expected = mapper.readValue(planned, new TypeReference<>() { });
            var snapshot = snapshots.payloadForJob(job.getId());
            Cluster cluster = clusters.findById(job.getCluster().getId()).orElseThrow();
            if (!snapshot.kubernetesWorkDir().equals(cluster.getKubernetesWorkDir())
                    || !snapshot.kubernetesVersion().equals(cluster.getKubernetesVersion())) {
                throw new IllegalStateException("当前集群配置与任务快照不一致");
            }
            List<Node> targets = nodes.findByClusterIdOrderById(job.getCluster().getId());
            String workloadOutput = "";
            for (var original : snapshot.nodes()) {
                Node node = targets.stream().filter(value -> InstallationSnapshotPayload.NodeTarget.from(value).equals(original))
                        .findFirst().orElse(null);
                String output = "";
                boolean primary = original.roles().contains("control_plane") && workloadOutput.isEmpty();
                if (node != null) {
                    try {
                        var result = sessions.withSession(cluster, node, session -> ssh.execute(session,
                                NODE_COMMAND + (primary ? WORKLOAD_COMMAND : ""), Duration.ofSeconds(75)));
                        if (result.exitCode() == 0) output = result.stdout();
                    } catch (Exception ignored) { /* 不把连接凭据或原始远程错误写进报告。 */ }
                }
                if (primary) workloadOutput = output;
                for (var version : expected) {
                    if (!version.kind().equals("binary")) continue;
                    if (version.key().equals("kubernetes") && !original.roles().contains("control_plane")
                            && !original.roles().contains("worker")) continue;
                    String prefix = version.key().equals("kubernetes") ? "__KF_KUBE__" : "__KF_RUNTIME__";
                    String actual = binaryVersion(output, prefix);
                    rows.add(row(version, original.hostname(), actual, "", "节点版本命令"));
                }
            }
            rows.addAll(workloads(expected, workloadOutput));
        } catch (Exception ignored) { message = "组件版本采集未完成；不能用计划版本代替实际检测值"; }
        try { reports.saveAndFlush(new JobComponentVersions(job.getId(), planned, mapper.writeValueAsString(rows), message)); }
        catch (java.io.IOException exception) { throw new IllegalStateException("组件版本报告保存失败"); }
    }

    List<Row> workloads(List<PlannedComponentVersions.Version> expected, String output) throws java.io.IOException {
        List<Row> rows = new ArrayList<>();
        String json = output.lines().filter(line -> line.startsWith("__KF_HELM__"))
                .map(line -> line.substring(11)).findFirst().orElse("[]");
        JsonNode releases;
        try {
            releases = mapper.readTree(json);
            if (releases == null || !releases.isArray()) releases = mapper.createArrayNode();
        } catch (java.io.IOException exception) { releases = mapper.createArrayNode(); }
        for (var version : expected) {
            if (version.kind().equals("binary")) continue;
            boolean found = false;
            if (version.kind().equals("image") || version.kind().equals("operator")) {
                for (String line : output.lines().filter(value -> value.startsWith("__KF_POD__")).toList()) {
                    String[] parts = line.substring(10).split("\\|", -1);
                    if (parts.length != 5 || !parts[0].equals(namespace(version.component()))) continue;
                    String actualImage = imageName(parts[3]);
                    boolean matches = version.kind().equals("image") ? actualImage.equals(imageName(version.reference()))
                            : actualImage.substring(actualImage.lastIndexOf('/') + 1).equalsIgnoreCase(version.name());
                    if (!matches) continue;
                    int separator = parts[3].lastIndexOf(':');
                    String actual = parts[3].contains("@") ? parts[3].substring(parts[3].indexOf('@') + 1)
                            : separator < parts[3].lastIndexOf('/') ? "" : parts[3].substring(separator + 1);
                    rows.add(row(version, parts[0] + "/" + parts[1] + "/" + parts[2], actual, parts[4], "Pod containerStatus/imageID"));
                    found = true;
                }
            } else if (version.kind().equals("helm")) {
                for (JsonNode release : releases) {
                    if (!release.path("namespace").asText().equals(namespace(version.component()))) continue;
                    if (!release.path("chart").asText().matches(Pattern.quote(version.name()) + "-v?[0-9]+\\.[0-9]+\\.[0-9]+(?:[-+][A-Za-z0-9.-]+)?")) continue;
                    rows.add(row(version, release.path("namespace").asText() + "/" + release.path("name").asText(),
                            release.path("app_version").asText(), release.path("chart").asText(), "Helm release 元数据"));
                    found = true;
                }
            }
            if (!found) rows.add(row(version, "工作负载", "", "", "未取得实际版本证据"));
        }
        return rows;
    }

    private Row row(PlannedComponentVersions.Version version, String target, String actual, String reference, String source) {
        String status = actual.isBlank() ? "unverified" : actual.replaceFirst("^v", "").equals(version.version().replaceFirst("^v", "")) ? "matched" : "mismatch";
        String detail = actual.isBlank() ? "未检测到版本，可能未安装或采集失败" : "";
        if (version.version().isBlank() || version.version().equals("未知")) {
            status = "unverified";
            detail = "计划版本未知，无法核对实际值";
        } else if (version.kind().equals("image") && actual.startsWith("sha256:") && !version.version().startsWith("sha256:")) {
            status = "unverified";
            detail = "仅检测到镜像摘要，无法核对计划标签";
        }
        if (version.kind().equals("helm") && !actual.isBlank() && !reference.equals(version.reference())) status = "mismatch";
        return new Row(version.key() + ":" + target, version.name(), target, version.version(), actual, reference, status,
                source, detail);
    }
    private String binaryVersion(String output, String prefix) {
        String line = output.lines().filter(value -> value.startsWith(prefix)).map(value -> value.substring(prefix.length())).findFirst().orElse("");
        var match = Pattern.compile("(?<![0-9])v?([0-9]+\\.[0-9]+\\.[0-9]+(?:[-+][A-Za-z0-9.-]+)?)").matcher(line);
        return match.find() ? match.group(1) : "";
    }
    private String imageName(String image) {
        String name = image.split("@", 2)[0];
        int colon = name.lastIndexOf(':');
        if (colon > name.lastIndexOf('/')) name = name.substring(0, colon);
        while (name.contains("/")) {
            String first = name.substring(0, name.indexOf('/'));
            if (!first.contains(".") && !first.contains(":") && !first.equals("localhost")) break;
            name = name.substring(name.indexOf('/') + 1);
        }
        return name;
    }
    private String namespace(String component) { return component.equals("redis_sentinel") ? "redis-sentinel" : "kubemate-system"; }
}
