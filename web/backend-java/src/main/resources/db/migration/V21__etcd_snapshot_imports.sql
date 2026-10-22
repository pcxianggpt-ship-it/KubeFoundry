CREATE TABLE etcd_snapshot_imports (
    id VARCHAR(36) PRIMARY KEY,
    cluster_id BIGINT NOT NULL REFERENCES clusters(id) ON DELETE CASCADE,
    job_id BIGINT NOT NULL UNIQUE REFERENCES jobs(id) ON DELETE CASCADE,
    source_install_job_id BIGINT NOT NULL,
    filename VARCHAR(160) NOT NULL,
    sha256 VARCHAR(64) NOT NULL,
    file_bytes BIGINT NOT NULL,
    status VARCHAR(32) NOT NULL,
    backup_id VARCHAR(128),
    original_created_at VARCHAR(64),
    message VARCHAR(256) NOT NULL,
    cleanup_pending BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_etcd_imports_cluster ON etcd_snapshot_imports(cluster_id, status);
