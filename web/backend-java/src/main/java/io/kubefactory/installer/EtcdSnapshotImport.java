package io.kubefactory.installer;

import jakarta.persistence.*;
import java.time.LocalDateTime;

@Entity @Table(name = "etcd_snapshot_imports")
public class EtcdSnapshotImport {
    @Id private String id;
    @Column(name = "cluster_id", nullable = false) private long clusterId;
    @Column(name = "job_id", nullable = false) private long jobId;
    @Column(name = "source_install_job_id", nullable = false) private long sourceInstallJobId;
    @Column(nullable = false) private String filename;
    @Column(nullable = false) private String sha256;
    @Column(name = "file_bytes", nullable = false) private long bytes;
    @Column(name = "snapshot_revision") private Long revision;
    @Column(nullable = false) private String status;
    @Column(name = "backup_id") private String backupId;
    @Column(name = "original_created_at") private String originalCreatedAt;
    @Column(nullable = false) private String message;
    @Column(name = "cleanup_pending", nullable = false) private boolean cleanupPending = true;
    @Column(name = "created_at", nullable = false, insertable = false, updatable = false) private LocalDateTime createdAt;
    protected EtcdSnapshotImport() { }
    EtcdSnapshotImport(EtcdImportStorage.Upload upload, long clusterId, long jobId, long sourceInstallJobId) {
        id = upload.id(); filename = upload.filename(); sha256 = upload.sha256(); bytes = upload.bytes();
        this.clusterId = clusterId; this.jobId = jobId; this.sourceInstallJobId = sourceInstallJobId;
        status = "queued"; message = "等待校验导入快照";
    }
    public String getId() { return id; }
    public long getClusterId() { return clusterId; }
    public long getJobId() { return jobId; }
    public long getSourceInstallJobId() { return sourceInstallJobId; }
    public String getFilename() { return filename; }
    public String getSha256() { return sha256; }
    public long getBytes() { return bytes; }
    public Long getRevision() { return revision; }
    void validated(long revision) {
        if (revision <= 0) throw new EtcdImportException("快照 revision 无效");
        this.revision = revision;
    }
    public String getStatus() { return status; }
    public String getBackupId() { return backupId; }
    public String getOriginalCreatedAt() { return originalCreatedAt; }
    public String getMessage() { return message; }
    public boolean isCleanupPending() { return cleanupPending; }
    void cleaned() { cleanupPending = false; }
    void registering(String backupId) { this.backupId = backupId; this.originalCreatedAt = null; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    void state(String status, String message) { this.status = status; this.message = message; }
    void ready(String backupId, String originalCreatedAt) {
        this.backupId = backupId; this.originalCreatedAt = originalCreatedAt;
        state("ready", "导入和校验通过，请单独确认恢复；尚未切换集群数据");
    }
}
