package io.kubefoundry.installer;

import io.kubefoundry.cluster.*;
import io.kubefoundry.cluster.ClusterService.ResourceNotFoundException;
import io.kubefoundry.job.*;
import io.kubefoundry.ssh.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

@Service
public class EtcdImportService {
    private final ClusterRepository clusters;
    private final NodeRepository nodes;
    private final InstallationSnapshotService installations;
    private final EtcdSnapshotImportRepository imports;
    private final EtcdImportStorage storage;
    private final InstallerAdmission admission;
    private final JobService jobs;
    private final JobExecutor executor;
    private final EventService events;
    private final EtcdBackupService backups;
    private final EtcdRestoreTools tools;
    private final RemoteSessionProvider sessions;
    private final SshService ssh;
    private final KubernetesSnapshotIdentity identity;
    private final Path script;
    private final Semaphore receiving = new Semaphore(2);

    EtcdImportService(ClusterRepository clusters, NodeRepository nodes, InstallationSnapshotService installations,
            EtcdSnapshotImportRepository imports, EtcdImportStorage storage, InstallerAdmission admission,
            JobService jobs, JobExecutor executor, EventService events, EtcdBackupService backups, EtcdRestoreTools tools,
            RemoteSessionProvider sessions, SshService ssh, KubernetesSnapshotIdentity identity,
            @Value("${kubefoundry.app-dir:${user.dir}}") String directory) {
        this.clusters = clusters; this.nodes = nodes; this.installations = installations; this.imports = imports;
        this.storage = storage; this.admission = admission; this.jobs = jobs; this.executor = executor; this.events = events;
        this.backups = backups; this.tools = tools; this.sessions = sessions; this.ssh = ssh; this.identity = identity;
        script = InstallPlanFactory.discoverProjectRoot(Path.of(directory)).resolve("scripts/steps/restore/import-etcd.sh");
    }

    public record Accepted(String id, long job_id, String status) { }
    public record View(String id, long job_id, String filename, long bytes, String sha256, String status,
                       String backup_id, java.time.LocalDateTime imported_at, String message, boolean cleanup_pending, Long revision) { }

    public List<View> list(long clusterId) {
        requireCluster(clusterId);
        return imports.findByClusterIdOrderByCreatedAtDesc(clusterId).stream().map(value ->
                new View(value.getId(), value.getJobId(), value.getFilename(), value.getBytes(), value.getSha256(),
                        value.getStatus(), value.getBackupId(), value.getCreatedAt(), value.getMessage(), value.isCleanupPending(), value.getRevision())).toList();
    }

    public Accepted start(long clusterId, MultipartFile file) throws Exception {
        if (!receiving.tryAcquire()) throw new EtcdImportException("正在接收其他快照，请稍后重试");
        EtcdImportStorage.Upload upload = null;
        boolean accepted = false;
        try {
            Cluster cluster = requireCluster(clusterId);
            var context = installations.latestInstallContext(clusterId);
            Node control = ClusterRestoreService.validateContext(cluster, nodes.findByClusterIdOrderById(clusterId), context);
            admission.requireNoActiveInstallerJob(clusterId);
            for (var previous : imports.findByClusterIdOrderByCreatedAtDesc(clusterId)) {
                if (previous.isCleanupPending() && List.of("ready", "failed").contains(previous.getStatus())
                        && !retryCleanup(previous.getId())) {
                    throw new EtcdImportException("上次导入的私有暂存尚未回收，请检查控制节点连接、权限和任务日志后重试");
                }
            }
            upload = storage.receive(file);
            EtcdImportStorage.Upload fixed = upload;
            long jobId = admission.submit(clusterId, () -> {
                Cluster current = requireCluster(clusterId);
                var latest = installations.latestInstallContext(clusterId);
                Node target = ClusterRestoreService.validateContext(current, nodes.findByClusterIdOrderById(clusterId), latest);
                if (latest.jobId() != context.jobId() || !latest.payload().equals(context.payload()) || !target.getId().equals(control.getId())) {
                    throw new EtcdImportException("上传期间原集群配置变化，请重新导入");
                }
                var step = new JobService.StepDefinition("校验并登记原集群快照", 1, 1, true,
                        List.of(JobService.NodeOperation.withOutcome(target.getId(), id -> execute(id, clusterId, fixed, context))),
                        null, "etcd-import", "etcd_import", "ETCD 快照导入", 1, 1);
                long id = jobs.submit(new JobService.JobDefinition(clusterId, "etcd_import", List.of(step)));
                imports.saveAndFlush(new EtcdSnapshotImport(fixed, clusterId, id, context.jobId()));
                return id;
            });
            accepted = true;
            return new Accepted(upload.id(), jobId, "queued");
        } catch (EtcdImportException exception) { throw exception;
        } catch (IllegalArgumentException exception) { throw new EtcdImportException(exception.getMessage());
        } finally {
            receiving.release();
            if (!accepted && upload != null) {
                storage.cleanup(upload.id());
                imports.findById(upload.id()).ifPresent(record -> {
                    state(record, "failed", "导入任务未能调度，原集群未恢复，可重新导入");
                    retryCleanup(record.getId());
                });
            }
        }
    }

    private JobService.NodeOutcome execute(long jobId, long clusterId, EtcdImportStorage.Upload upload,
            InstallationSnapshotService.LatestInstallContext accepted) {
        EtcdSnapshotImport record = imports.findById(upload.id()).orElseThrow();
        try {
            Cluster cluster = requireCluster(clusterId);
            var latest = installations.latestInstallContext(clusterId);
            Node control = ClusterRestoreService.validateContext(cluster, nodes.findByClusterIdOrderById(clusterId), latest);
            if (latest.jobId() != accepted.jobId() || !latest.payload().equals(accepted.payload())) {
                throw new EtcdImportException("原安装来源已变化");
            }
            state(record, "validating", "正在检查原节点受管备份和快照来源");
            var catalog = backups.forNode(cluster, control);
            var existing = catalog.stream().filter(value -> value.integrity().equals("verified")
                    && value.sha256().equals(upload.sha256())).findFirst();
            sessions.withSession(cluster, control, session -> {
                EtcdRestoreTools.Stage stage = tools.job(session, control.getArchitecture(), jobId);
                String remote = stage.directory() + "/snapshot.db";
                try {
                    state(record, "transferring", "正在向控制节点传输敏感快照");
                    ssh.preflightUploads(session, List.of(new SshService.Upload(upload.path(), remote, false)));
                    String capacity = "set -e; available=$(df -Pk -- " + q(stage.directory())
                            + " | awk 'NR==2 {print $4}'); [[ $available =~ ^[0-9]+$ ]] && (( available * 1024 >= "
                            + upload.bytes() + " * 6 + 134217728 ))";
                    if (ssh.execute(session, capacity, Duration.ofSeconds(30)).exitCode() != 0) {
                        throw new EtcdImportException("控制节点导入暂存及隔离检查空间不足");
                    }
                    ssh.uploadEtcdSnapshot(session, upload.path(), jobId, upload.id());
                    state(record, "validating", "正在隔离检查快照内部状态、原集群 CA、软件版本和节点拓扑");
                    var result = ssh.execute(session, command(record, "inspect"), Duration.ofMinutes(20));
                    if (result.exitCode() != 0) throw new EtcdImportException("隔离快照检查失败；原控制面未改动");
                    Map<String, String> markers = markers(result.stdout());
                    String revision = required(markers, "REVISION");
                    if (!revision.matches("[1-9][0-9]{0,17}")) throw new EtcdImportException("快照 revision 无效");
                    identity.verify(required(markers, "CLUSTER_INFO"), required(markers, "KUBEADM"),
                            required(markers, "NODES"), required(markers, "CA"), accepted.payload());
                    record.validated(Long.parseLong(revision));
                    imports.saveAndFlush(record);
                    if (existing.isPresent()) {
                        record.ready(existing.get().backupId(), existing.get().createdAt());
                        imports.saveAndFlush(record);
                        return result;
                    }
                    // 先落库登记意图；即使发布后断连，也不能把导入文件当作原生备份。
                    var occupied = catalog.stream().map(EtcdBackupService.Backup::backupId).collect(java.util.stream.Collectors.toSet());
                    var timestamp = java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
                    String candidate = null;
                    for (int offset = 0; offset <= 120; offset++) {
                        String id = "kubefoundry-etcd-" + java.time.format.DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'")
                                .withZone(java.time.ZoneOffset.UTC).format(timestamp.plusSeconds(offset)) + ".db";
                        if (!occupied.contains(id)) { candidate = id; break; }
                    }
                    if (candidate == null) throw new EtcdImportException("没有可用的登记标识");
                    record.registering(candidate);
                    state(record, "registering", "身份校验通过，正在登记受管备份；不会自动恢复");
                    var registered = ssh.execute(session, command(record, "register"), Duration.ofMinutes(20));
                    if (registered.exitCode() != 0) throw new EtcdImportException("受管快照登记失败，请检查备份目录、锁与空间");
                    String id = required(markers(registered.stdout()), "BACKUP_ID");
                    if (!id.equals(record.getBackupId())) throw new EtcdImportException("受管快照标识无效");
                    record.ready(id, null);
                    imports.saveAndFlush(record);
                    return registered;
                } finally {
                    // 敏感快照本体和隔离数据不留在作业工具目录；工具可以保留用于诊断。
                    try {
                        if (ssh.execute(session, command(record, "cleanup"), Duration.ofMinutes(3)).exitCode() != 0) {
                            throw new java.io.IOException("远端私有暂存清理未完成");
                        }
                        storage.cleanup(upload.id());
                        record.cleaned();
                        imports.saveAndFlush(record);
                    } catch (Exception cleanup) {
                        events.publish(jobId, "log", Map.of("message", "私有暂存清理待重试；重启或再次导入时会回收本任务资源"));
                    }
                }
            });
            return JobService.NodeOutcome.successful();
        } catch (Exception exception) {
            state(record, "failed", exception instanceof EtcdImportException
                    ? exception.getMessage() + "；原控制面未切换"
                    : "快照导入未完成，原控制面未切换；请核对文件完整性、原集群身份、版本、权限和可用空间");
            return new JobService.NodeOutcome(false, 1, record.getMessage(), null);
        } finally {
            try { storage.cleanup(upload.id()); }
            catch (java.io.IOException ignored) { /* 私有暂存清理由重启回收再次处理。 */ }
        }
    }

    private String command(EtcdSnapshotImport record, String action) throws java.io.IOException {
        if (!Files.isRegularFile(script, LinkOption.NOFOLLOW_LINKS)) throw new IllegalStateException("发行包缺少导入校验脚本");
        return "set -e; unset KF_SYSTEM_ROOT; export KF_IMPORT_JOB_ID=" + record.getJobId() + " KF_IMPORT_SHA256=" + q(record.getSha256())
                + " KF_IMPORT_TOKEN=" + q(record.getId()) + " KF_IMPORT_ACTION=" + q(action)
                + " KF_IMPORT_BACKUP_ID=" + q(record.getBackupId() == null ? "" : record.getBackupId())
                + "; exec timeout --signal=TERM --kill-after=90s 15m /bin/bash -p -c " + q(Files.readString(script));
    }
    private Map<String, String> markers(String output) {
        Map<String, String> result = new HashMap<>();
        for (String line : output.lines().toList()) {
            if (!line.startsWith("__KF_")) continue;
            int end = line.indexOf("__", 5);
            if (end > 5) {
                String key = line.substring(5, end);
                if (result.put(key, line.substring(end + 2)) != null) throw new EtcdImportException("导入校验返回重复字段");
            }
        }
        return result;
    }
    private String required(Map<String, String> values, String key) {
        String value = values.get(key);
        if (value == null || value.isBlank()) throw new EtcdImportException("导入校验结果不完整");
        return value;
    }
    private void state(EtcdSnapshotImport record, String status, String message) {
        record.state(status, message); imports.saveAndFlush(record);
        events.publish(record.getJobId(), "log", Map.of("message", message));
    }
    private Cluster requireCluster(long id) { return clusters.findById(id).orElseThrow(() -> ResourceNotFoundException.cluster(id)); }
    private String q(String value) { return RuntimeEnvRenderer.shellQuote(value); }

    @EventListener(ApplicationReadyEvent.class)
    public void recoverInterrupted() {
        for (var record : imports.findByStatusIn(List.of("queued", "transferring", "validating", "registering"))) {
            record.state("failed", "管理端重启，导入已中断；原集群未自动恢复，可重新导入");
            imports.saveAndFlush(record);
            try { storage.cleanup(record.getId()); } catch (java.io.IOException ignored) { }
        }
        for (var record : imports.findByCleanupPendingTrue()) {
            try { executor.submit(() -> retryCleanup(record.getId())); }
            catch (JobQueueFullException ignored) { /* 保留待清理状态，再次导入时重试。 */ }
        }
    }

    synchronized boolean retryCleanup(String id) {
        var record = imports.findById(id).orElseThrow();
        if (!record.isCleanupPending()) return true;
        if (!List.of("ready", "failed").contains(record.getStatus())) return false;
        try {
            Cluster cluster = requireCluster(record.getClusterId());
            var original = installations.payloadForJob(record.getSourceInstallJobId());
            Node control = nodes.findByClusterIdOrderById(cluster.getId()).stream()
                    .filter(node -> original.nodes().stream().anyMatch(target -> target.roles().contains("control_plane")
                            && target.equals(InstallationSnapshotPayload.NodeTarget.from(node)))).findFirst().orElseThrow();
            var result = sessions.withSession(cluster, control, session -> ssh.execute(session,
                    command(record, "cleanup"), Duration.ofMinutes(3)));
            if (result.exitCode() != 0) return false;
            storage.cleanup(record.getId());
            record.cleaned();
            imports.saveAndFlush(record);
            return true;
        } catch (Exception ignored) { return false; }
    }
}
