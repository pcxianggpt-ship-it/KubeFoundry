package io.kubefactory.installer;

import jakarta.persistence.*;

@Entity
@Table(name = "precheck_contexts")
public class PrecheckContext {
    @Id @Column(name = "job_id") private long jobId;
    @Column(nullable = false) private String fingerprint;
    protected PrecheckContext() { }
    PrecheckContext(long jobId, String fingerprint) { this.jobId = jobId; this.fingerprint = fingerprint; }
    public String getFingerprint() { return fingerprint; }
}
