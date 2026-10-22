package io.kubefoundry.installer;

import jakarta.persistence.*;
import java.time.LocalDateTime;

@Entity
@Table(name = "job_component_versions")
public class JobComponentVersions {
    @Id @Column(name = "job_id") private long jobId;
    @Column(name = "planned_json", nullable = false, columnDefinition = "CLOB") private String plannedJson;
    @Column(name = "rows_json", nullable = false, columnDefinition = "CLOB") private String rowsJson;
    @Column(name = "collected_at", nullable = false) private LocalDateTime collectedAt;
    @Column(nullable = false) private String message;
    protected JobComponentVersions() { }
    JobComponentVersions(long jobId, String planned, String rows, String message) {
        this.jobId = jobId;
        plannedJson = planned;
        rowsJson = rows;
        this.message = message;
        collectedAt = LocalDateTime.now();
    }
    public String getPlannedJson() { return plannedJson; }
    public String getRowsJson() { return rowsJson; }
    public LocalDateTime getCollectedAt() { return collectedAt; }
    public String getMessage() { return message; }
}
