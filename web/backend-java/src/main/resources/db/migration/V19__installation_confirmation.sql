CREATE TABLE precheck_contexts (
    job_id BIGINT PRIMARY KEY REFERENCES jobs(id) ON DELETE CASCADE,
    fingerprint VARCHAR(64) NOT NULL
);

CREATE TABLE install_confirmations (
    id VARCHAR(36) PRIMARY KEY,
    cluster_id BIGINT NOT NULL REFERENCES clusters(id) ON DELETE CASCADE,
    precheck_job_id BIGINT NOT NULL REFERENCES jobs(id) ON DELETE CASCADE,
    fingerprint VARCHAR(64) NOT NULL,
    versions_json CLOB NOT NULL,
    expires_at TIMESTAMP NOT NULL,
    job_id BIGINT REFERENCES jobs(id) ON DELETE CASCADE
);
CREATE INDEX idx_install_confirmations_cluster ON install_confirmations(cluster_id);
