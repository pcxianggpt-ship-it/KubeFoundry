package io.kubefoundry.installer;

import io.kubefoundry.cluster.Cluster;
import io.kubefoundry.job.Job;
import jakarta.persistence.*;
import java.time.LocalDateTime;

/** 恢复提交时保存的不可变、无凭据审计证据。 */
@Entity
@Table(name = "cluster_restore_snapshots")
public class ClusterRestoreSnapshot {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @OneToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "job_id", nullable = false, unique = true, updatable = false) private Job job;
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "cluster_id", nullable = false, updatable = false) private Cluster cluster;
    @Column(name = "source_install_job_id", nullable = false, updatable = false) private long sourceInstallJobId;
    @Column(name = "snapshot_json", nullable = false, updatable = false, columnDefinition = "CLOB") private String snapshotJson;
    @Column(name = "created_at", nullable = false, insertable = false, updatable = false) private LocalDateTime createdAt;
    protected ClusterRestoreSnapshot() { }
    public ClusterRestoreSnapshot(Job job, Cluster cluster, long sourceInstallJobId, String snapshotJson) {
        this.job = job;
        this.cluster = cluster;
        this.sourceInstallJobId = sourceInstallJobId;
        this.snapshotJson = snapshotJson;
    }
    public String getSnapshotJson() { return snapshotJson; }
    public long getSourceInstallJobId() { return sourceInstallJobId; }
}
