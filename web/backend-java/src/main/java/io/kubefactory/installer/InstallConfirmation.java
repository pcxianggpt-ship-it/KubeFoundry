package io.kubefactory.installer;

import jakarta.persistence.*;
import java.time.LocalDateTime;
import java.util.UUID;

/** 只保存摘要和可公开的计划版本，不保存凭据或完整运行参数。 */
@Entity
@Table(name = "install_confirmations")
public class InstallConfirmation {
    @Id private String id;
    @Column(name = "cluster_id", nullable = false) private long clusterId;
    @Column(name = "precheck_job_id", nullable = false) private long precheckJobId;
    @Column(nullable = false) private String fingerprint;
    @Column(name = "versions_json", nullable = false, columnDefinition = "CLOB") private String versionsJson;
    @Column(name = "expires_at", nullable = false) private LocalDateTime expiresAt;
    @Column(name = "job_id") private Long jobId;

    protected InstallConfirmation() { }
    InstallConfirmation(long clusterId, long precheckJobId, String fingerprint, String versionsJson) {
        id = UUID.randomUUID().toString();
        this.clusterId = clusterId;
        this.precheckJobId = precheckJobId;
        this.fingerprint = fingerprint;
        this.versionsJson = versionsJson;
        expiresAt = LocalDateTime.now().plusMinutes(15);
    }
    public String getId() { return id; }
    public long getClusterId() { return clusterId; }
    public long getPrecheckJobId() { return precheckJobId; }
    public String getFingerprint() { return fingerprint; }
    public String getVersionsJson() { return versionsJson; }
    public LocalDateTime getExpiresAt() { return expiresAt; }
    public Long getJobId() { return jobId; }
    void accept(long jobId) { this.jobId = jobId; }
}
