package io.kubefoundry.installer;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.kubefoundry.cluster.Cluster;
import io.kubefoundry.cluster.ClusterRepository;
import io.kubefoundry.cluster.ClusterService.ResourceNotFoundException;
import io.kubefoundry.cluster.Node;
import io.kubefoundry.cluster.NodeRepository;
import io.kubefoundry.job.JobService;
import io.kubefoundry.ssh.SshCommandResult;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Service;

/** 恢复是独立受控任务；不复用安装、组件安装或重置的完成状态。 */
@Service
public class ClusterRestoreService {
    public static final String JOB_TYPE = "restore";
    private final ClusterRepository clusters;
    private final NodeRepository nodes;
    private final InstallationSnapshotService installations;
    private final ClusterRestoreSnapshotRepository snapshots;
    private final InstallerAdmission admission;
    private final JobService jobs;
    private final EtcdBackupService backups;
    private final EtcdRestoreScripts scripts;
    private final RemoteStepRunner runner;
    private final RemoteSessionProvider sessions;
    private final EtcdRestoreTools tools;
    private final ObjectMapper mapper;
    private EtcdSnapshotImportRepository imports;

    @org.springframework.beans.factory.annotation.Autowired
    void imports(EtcdSnapshotImportRepository imports) { this.imports = imports; }

    private void requireImportSource(long clusterId, Request request, long installJobId) {
        if (imports == null) return;
        var sources = imports.findByClusterIdOrderByCreatedAtDesc(clusterId).stream()
                .filter(value -> request.backupId().equals(value.getBackupId()) && request.sha256().equals(value.getSha256())).toList();
        if (!sources.isEmpty() && sources.stream().noneMatch(value -> "ready".equals(value.getStatus())
                && value.getSourceInstallJobId() == installJobId)) {
            throw new IllegalArgumentException("导入快照没有匹配当前原安装来源的成功校验记录，请重新导入核对");
        }
    }

    public ClusterRestoreService(ClusterRepository clusters, NodeRepository nodes,
            InstallationSnapshotService installations, ClusterRestoreSnapshotRepository snapshots,
            InstallerAdmission admission, JobService jobs, EtcdBackupService backups,
            EtcdRestoreScripts scripts, RemoteStepRunner runner, RemoteSessionProvider sessions,
            EtcdRestoreTools tools, ObjectMapper mapper) {
        this.clusters = clusters;
        this.nodes = nodes;
        this.installations = installations;
        this.snapshots = snapshots;
        this.admission = admission;
        this.jobs = jobs;
        this.backups = backups;
        this.scripts = scripts;
        this.runner = runner;
        this.sessions = sessions;
        this.tools = tools;
        this.mapper = mapper;
    }

    public long start(long clusterId, Request request) {
        Cluster cluster = requireCluster(clusterId);
        requireRequest(cluster, request);
        InstallationSnapshotService.LatestInstallContext context = installations.latestInstallContext(clusterId);
        Node primary = validateContext(cluster, nodes.findByClusterIdOrderById(clusterId), context);
        requireImportSource(clusterId, request, context.jobId());
        if (request.nodeId() != primary.getId()) throw new IllegalArgumentException("只能选择原单控制节点的受管备份");
        EtcdBackupService.Backup selected;
        try {
            selected = backups.forNode(cluster, primary).stream()
                    .filter(value -> value.backupId().equals(request.backupId())
                            && "verified".equals(value.integrity()) && value.sha256().equals(request.sha256()))
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("所选受管备份不存在、已变化或未通过完整性检查"));
        } catch (IllegalArgumentException exception) { throw exception; }
        catch (Exception exception) { throw new IllegalArgumentException("无法验证所选控制节点备份，请检查 SSH/root 执行权限"); }
        return admission.submit(clusterId, () -> {
            Cluster admitted = requireCluster(clusterId);
            requireRequest(admitted, request);
            InstallationSnapshotService.LatestInstallContext latest = installations.latestInstallContext(clusterId);
            List<Node> targets = nodes.findByClusterIdOrderById(clusterId);
            Node control = validateContext(admitted, targets, latest);
            requireImportSource(clusterId, request, latest.jobId());
            if (latest.jobId() != context.jobId() || !latest.payload().equals(context.payload())
                    || !Objects.equals(control.getId(), primary.getId())) {
                throw new IllegalArgumentException("恢复准备期间原安装快照或节点发生变化，请重新选择备份");
            }
            // 只白名单记录恢复所需证据，不复制可能含私密运行参数的完整安装配置。
            String audit = serialize(Map.of("schema_version", 1, "backup", selected,
                    "source_install_job_id", latest.jobId(), "installation", auditInstallation(latest.payload()),
                    "confirmation_phrase", request.confirmationPhrase()));
            long jobId = jobs.submit(new JobService.JobDefinition(clusterId, JOB_TYPE,
                    List.of(step("恢复前完整性与环境检查", "etcd-restore-preflight", 1,
                                    control, id -> execute(id, admitted.getId(), control.getId(), selected, latest, "preflight")),
                            step("恢复 etcd 并验证原集群", "etcd-restore", 2,
                                    control, id -> execute(id, admitted.getId(), control.getId(), selected, latest, "restore")))));
            snapshots.saveAndFlush(new ClusterRestoreSnapshot(jobs.get(jobId), admitted, latest.jobId(), audit));
            return jobId;
        });
    }

    private JobService.NodeOutcome execute(long jobId, long clusterId, long nodeId,
            EtcdBackupService.Backup backup, InstallationSnapshotService.LatestInstallContext accepted, String action) {
        try {
            // 配置锁以外再检查一次，队列等待期间的漂移也必须先失败。
            Cluster cluster = requireCluster(clusterId);
            InstallationSnapshotService.LatestInstallContext latest = installations.latestInstallContext(clusterId);
            Node node = validateContext(cluster, nodes.findByClusterIdOrderById(clusterId), latest);
            if (latest.jobId() != accepted.jobId() || !latest.payload().equals(accepted.payload())
                    || node.getId() != nodeId) {
                throw new IllegalArgumentException("恢复任务接受后原安装来源或节点发生变化");
            }
            InstallationSnapshotPayload original = accepted.payload();
            EtcdRestoreTools.Stage stagedTools = prepareTools(jobId, cluster, node);
            Map<String, String> values = new LinkedHashMap<>();
            values.put("KF_RESTORE_ACTION", action);
            values.put("KF_RESTORE_JOB_ID", Long.toString(jobId));
            values.put("KF_RESTORE_BACKUP_ID", backup.backupId());
            values.put("KF_RESTORE_SHA256", backup.sha256());
            values.put("KF_RESTORE_HOSTNAME", node.getHostname());
            values.put("KF_RESTORE_K8S_VERSION", original.kubernetesVersion());
            values.put("KF_RESTORE_NODE_NAMES", String.join(",", original.nodes().stream()
                    .filter(value -> value.roles().contains("control_plane") || value.roles().contains("worker"))
                    .map(InstallationSnapshotPayload.NodeTarget::hostname).sorted().toList()));
            InstallationSnapshotPayload.RuntimeConfiguration runtime = original.runtimeSettings().get(node.getId());
            String data = runtime == null ? original.kubernetesWorkDir() + "/etcd_root"
                    : runtime.env().getOrDefault("etcd_data_dir", original.kubernetesWorkDir() + "/etcd_root");
            values.put("KF_RESTORE_ETCD_DATA_DIR", data);
            values.put("KF_RESTORE_WORK_DIR", original.kubernetesWorkDir());
            values.put("KF_RESTORE_TOOLS_DIR", stagedTools.directory());
            if (!stagedTools.etcdutl().isEmpty()) values.put("KF_RESTORE_ETCDUTL", stagedTools.etcdutl());
            RemoteStepRunner.CommandOutcome outcome = runner.runCommandCapture(jobId, cluster, node,
                    "etcd-restore-" + action, scripts.command(values), Duration.ofMinutes(60));
            return new JobService.NodeOutcome(outcome.exitCode() == 0, outcome.exitCode(),
                    outcome.exitCode() == 0 ? "preflight".equals(action) ? "恢复预检查通过" : "同版本 etcd 恢复与健康检查通过"
                            : failureMessage(jobId, action, outcome), outcome.logPath());
        } catch (Exception exception) {
            return new JobService.NodeOutcome(false, 1, "恢复准备失败: " + exception.getMessage(), "");
        }
    }

    private static String failureMessage(long jobId, String action, RemoteStepRunner.CommandOutcome outcome) {
        if ("preflight".equals(action)) return "恢复预检查失败，原集群数据未切换，请查看日志";
        String evidence = "/var/backups/kubefoundry/restore/job-" + jobId;
        if ((outcome.stdout() + outcome.stderr()).contains("API 已开放后发生失败")) {
            return "恢复需人工处理：API 已开放后任务失败，请核查控制面暂停状态，禁止自动启用旧数据；诊断目录=" + evidence;
        }
        return "恢复失败，请查看日志及诊断目录=" + evidence + "；禁止直接续跑破坏性阶段";
    }

    private static Map<String, Object> auditInstallation(InstallationSnapshotPayload original) {
        return Map.of("cluster_id", original.clusterId(), "cluster_name", original.clusterName(),
                "kubernetesVersion", original.kubernetesVersion(), "kubernetes_work_dir", original.kubernetesWorkDir(),
                "nodes", original.nodes().stream().map(node -> Map.of(
                        "id", node.id(), "hostname", node.hostname(), "ip", node.ip(),
                        "roles", node.roles(), "architecture", node.architecture())).toList());
    }

    private EtcdRestoreTools.Stage prepareTools(long jobId, Cluster cluster, Node node) throws Exception {
        java.util.concurrent.atomic.AtomicReference<EtcdRestoreTools.Stage> prepared = new java.util.concurrent.atomic.AtomicReference<>();
        sessions.withSession(cluster, node, session -> {
            prepared.set(tools.job(session, node.getArchitecture(), jobId));
            return new SshCommandResult(0, "", "");
        });
        return Objects.requireNonNull(prepared.get(), "恢复工具未准备完成");
    }

    static Node validateContext(Cluster cluster, List<Node> current,
            InstallationSnapshotService.LatestInstallContext context) {
        InstallationSnapshotPayload original = context.payload();
        if (!cluster.isInstallationLocked()) throw new IllegalArgumentException("已重置或未安装的集群不能提交 etcd 恢复");
        if (!"success".equals(context.jobStatus())) throw new IllegalArgumentException("必须具有已成功完成的原安装快照");
        if (original.clusterId() != cluster.getId()
                || !Objects.equals(original.kubernetesVersion(), cluster.getKubernetesVersion())
                || !Objects.equals(original.kubernetesWorkDir(), cluster.getKubernetesWorkDir())
                || original.clusterConfiguration() == null
                || !Objects.equals(original.clusterConfiguration(), InstallationSnapshotPayload.ClusterTarget.from(cluster))) {
            throw new IllegalArgumentException("本期恢复禁止修改 Kubernetes 软件版本或原工作目录");
        }
        if (current.size() != original.nodes().size()
                || current.stream().map(Node::getId).distinct().count() != current.size()) {
            throw new IllegalArgumentException("恢复必须保持原完整节点拓扑不变");
        }
        for (InstallationSnapshotPayload.NodeTarget target : original.nodes()) {
            Node node = current.stream().filter(value -> value.getId() == target.id()).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("原安装节点已不存在"));
            InstallationSnapshotPayload.NodeTarget actual = InstallationSnapshotPayload.NodeTarget.from(node);
            if (!Objects.equals(target.hostname(), actual.hostname()) || !Objects.equals(target.ip(), actual.ip())
                    || !Objects.equals(target.sshUser(), actual.sshUser()) || target.sshPort() != actual.sshPort()
                    || !Objects.equals(target.roles(), actual.roles())
                    || !Objects.equals(target.architecture(), actual.architecture())
                    || !Objects.equals(target.hostFingerprint(), actual.hostFingerprint()) || node.isDraft()) {
                throw new IllegalArgumentException("恢复必须保持原节点拓扑、架构及 SSH 身份不变: " + target.hostname());
            }
        }
        List<Node> controls = current.stream().filter(node -> node.hasRole("control_plane")
                || "control_plane".equals(node.getRole())).toList();
        if (controls.size() != 1) throw new IllegalArgumentException("本期仅支持单控制节点；多控制面与外部 etcd 恢复尚不支持");
        return controls.get(0);
    }

    private static void requireRequest(Cluster cluster, Request request) {
        if (request == null || !request.acknowledged()
                || !("RESTORE " + cluster.getName()).equals(request.confirmationPhrase())) {
            throw new IllegalArgumentException("恢复将回退整个 Kubernetes 集群状态，请确认并输入 RESTORE " + cluster.getName());
        }
        if (!EtcdBackupService.validId(request.backupId()) || request.nodeId() <= 0
                || request.sha256() == null || !request.sha256().matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("只能使用列表返回的受管备份 ID、节点及 SHA-256 摘要");
        }
    }

    private Cluster requireCluster(long clusterId) {
        return clusters.findById(clusterId).orElseThrow(() -> ResourceNotFoundException.cluster(clusterId));
    }
    private String serialize(Object value) {
        try { return mapper.writeValueAsString(value); }
        catch (JsonProcessingException exception) { throw new IllegalStateException("恢复审计快照保存失败", exception); }
    }
    private static JobService.StepDefinition step(String name, String key, int order, Node node,
            JobService.OutcomeJobAction action) {
        return new JobService.StepDefinition(name, order, 1, true,
                List.of(JobService.NodeOperation.withOutcome(node.getId(), action)), null,
                key, "etcd_restore", "同版本 etcd 恢复", 1, order);
    }

    public record Request(@JsonProperty("node_id") long nodeId,
            @JsonProperty("backup_id") String backupId, String sha256, boolean acknowledged,
            @JsonProperty("confirmation_phrase") String confirmationPhrase) { }
}
