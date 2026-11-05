package io.kubefactory.installer;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import io.kubefactory.cluster.Cluster;
import io.kubefactory.cluster.ClusterRepository;
import io.kubefactory.cluster.ClusterService.ResourceNotFoundException;
import io.kubefactory.cluster.Node;
import io.kubefactory.cluster.NodeRepository;
import io.kubefactory.ssh.SshCommandResult;
import io.kubefactory.ssh.SshService;
import java.io.IOException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

@Service
public class EtcdBackupService {
    private static final ObjectReader STATUS_READER = new ObjectMapper().reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private final ClusterRepository clusters;
    private final NodeRepository nodes;
    private final RemoteSessionProvider sessions;
    private final SshService ssh;
    private final EtcdRestoreScripts scripts;
    private EtcdSnapshotImportRepository imports;
    private InstallationSnapshotService installations;

    @org.springframework.beans.factory.annotation.Autowired
    void imports(EtcdSnapshotImportRepository imports) { this.imports = imports; }
    @org.springframework.beans.factory.annotation.Autowired
    void installations(InstallationSnapshotService installations) { this.installations = installations; }

    public EtcdBackupService(ClusterRepository clusters, NodeRepository nodes,
            RemoteSessionProvider sessions, SshService ssh, EtcdRestoreScripts scripts) {
        this.clusters = clusters;
        this.nodes = nodes;
        this.sessions = sessions;
        this.ssh = ssh;
        this.scripts = scripts;
    }

    public Catalog list(long clusterId) {
        Cluster cluster = clusters.findById(clusterId).orElseThrow(() -> ResourceNotFoundException.cluster(clusterId));
        List<Node> controls = nodes.findByClusterIdOrderById(clusterId).stream()
                .filter(node -> !node.isDraft() && (node.hasRole("control_plane") || "control_plane".equals(node.getRole())))
                .toList();
        List<Backup> items = new ArrayList<>();
        List<ScanError> errors = new ArrayList<>();
        for (Node node : controls) {
            try { items.addAll(forNode(cluster, node)); }
            catch (Exception exception) {
                errors.add(new ScanError(node.getId(), node.getHostname(),
                        "无法读取该控制节点的受管备份，请检查 SSH/root 权限和备份目录"));
            }
        }
        items.sort(Comparator.comparing((Backup backup) -> backup.createdAt() == null ? backup.importedAt() : backup.createdAt(),
                Comparator.nullsLast(Comparator.reverseOrder())).thenComparingLong(Backup::nodeId));
        boolean supported = controls.size() == 1;
        return new Catalog(List.copyOf(items), List.copyOf(errors), supported,
                supported ? "仅支持原节点拓扑、当前 Kubernetes/etcd 版本不变的恢复；提交时仍会检查安装快照和工具能力"
                        : "本期仅支持单控制节点的受管本地 etcd，禁止多控制面或外部 etcd 恢复");
    }

    List<Backup> forNode(Cluster cluster, Node node) throws Exception {
        SshCommandResult result = sessions.withSession(cluster, node, session ->
                ssh.execute(session, scripts.command(Map.of("KF_RESTORE_ACTION", "list")), Duration.ofMinutes(10)));
        if (result.exitCode() != 0) throw new IllegalArgumentException("受管 etcd 备份扫描失败");
        List<Backup> found = parse(node, result.stdout());
        if (imports == null) return found;
        var imported = imports.findByClusterIdOrderByCreatedAtDesc(cluster.getId());
        long sourceJob = -1;
        if (!imported.isEmpty() && installations != null) {
            try { sourceJob = installations.latestInstallContext(cluster.getId()).jobId(); }
            catch (IllegalArgumentException ignored) { /* 缺少当前来源时只展示文件，不允许恢复导入备份。 */ }
        }
        final long expectedSource = sourceJob;
        return found.stream().map(backup -> {
            var sources = imported.stream().filter(value -> backup.backupId().equals(value.getBackupId())
                    && backup.sha256().equals(value.getSha256())).toList();
            if (sources.isEmpty()) return backup;
            var value = sources.get(0);
            boolean validated = sources.stream().anyMatch(candidate -> "ready".equals(candidate.getStatus())
                    && candidate.getSourceInstallJobId() == expectedSource);
            return new Backup(backup.nodeId(), backup.hostname(), backup.backupId(), value.getOriginalCreatedAt(),
                    backup.bytes(), backup.revision(), backup.sha256(), backup.integrity(),
                    validated ? backup.message() : "导入来源未完成当前原安装校验，请重新导入核对", "imported",
                    value.getCreatedAt() == null ? null : value.getCreatedAt().atZone(java.time.ZoneId.systemDefault()).toInstant().toString(),
                    value.getFilename(), validated);
        }).toList();
    }

    static List<Backup> parse(Node node, String output) {
        List<Backup> result = new ArrayList<>();
        for (String line : output.split("\\R")) {
            if (!line.startsWith("__KF_BACKUP__")) continue;
            String[] fields = line.substring("__KF_BACKUP__".length()).split("\\|", -1);
            if (fields.length != 5 || !validId(fields[0])) continue;
            try {
                var identifier = java.util.regex.Pattern.compile(
                        "(?:kubefactory|kubefoundry)-etcd-([0-9]{8}T[0-9]{6}Z)\\.db").matcher(fields[0]);
                if (!identifier.matches()) continue;
                String timestamp = identifier.group(1);
                String created = LocalDateTime.parse(timestamp, DateTimeFormatter
                        .ofPattern("uuuuMMdd'T'HHmmss'Z'").withResolverStyle(ResolverStyle.STRICT))
                        .toInstant(ZoneOffset.UTC).toString();
                long revision = readRevision(fields[2]);
                boolean valid = "verified".equals(fields[4]) && fields[3].matches("[0-9a-f]{64}")
                        && Long.parseLong(fields[1]) > 0 && revision > 0;
                result.add(new Backup(node.getId(), node.getHostname(), fields[0], created,
                        valid ? Long.parseLong(fields[1]) : 0, valid ? revision : 0,
                        valid ? fields[3] : "", valid ? "verified" : "invalid",
                        valid ? "受管附件及 SHA-256 验证通过；恢复前还会验证快照内部状态" : "快照或完整性附件缺失、损坏或路径权限不安全"));
            } catch (IllegalArgumentException | java.time.DateTimeException ignored) {
                // 不接受不完整的远程协议行，也不把远程原始文本回显到 API。
            }
        }
        return List.copyOf(result);
    }

    private static long readRevision(String encoded) {
        try {
            JsonNode status = STATUS_READER.readTree(Base64.getDecoder().decode(encoded));
            JsonNode revision = status == null ? null : status.get("revision");
            return revision != null && revision.isIntegralNumber() && revision.asText().matches("[1-9][0-9]{0,17}")
                    ? revision.longValue() : 0;
        } catch (IOException | IllegalArgumentException exception) {
            return 0;
        }
    }

    static boolean validId(String value) {
        return value != null && value.matches("(?:kubefactory|kubefoundry)-etcd-[0-9]{8}T[0-9]{6}Z\\.db");
    }

    public record Backup(@JsonProperty("node_id") long nodeId, String hostname,
            @JsonProperty("backup_id") String backupId, @JsonProperty("created_at") String createdAt,
            long bytes, long revision, String sha256, String integrity, String message, String source,
            @JsonProperty("imported_at") String importedAt, @JsonProperty("original_filename") String originalFilename,
            @JsonProperty("source_validated") boolean sourceValidated) {
        public Backup(long nodeId, String hostname, String backupId, String createdAt, long bytes, long revision,
                String sha256, String integrity, String message) {
            this(nodeId, hostname, backupId, createdAt, bytes, revision, sha256, integrity, message, "managed", null, null, true);
        }
    }
    public record ScanError(@JsonProperty("node_id") long nodeId, String hostname, String message) { }
    public record Catalog(List<Backup> items, List<ScanError> errors,
            @JsonProperty("restore_supported") boolean restoreSupported, String restriction) { }
}
