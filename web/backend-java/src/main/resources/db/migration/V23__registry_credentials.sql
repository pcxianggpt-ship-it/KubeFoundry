CREATE TABLE registry_credentials (
    id VARCHAR(36) PRIMARY KEY,
    cluster_id BIGINT NOT NULL REFERENCES clusters(id) ON DELETE CASCADE,
    normalized_origin VARCHAR(320) NOT NULL,
    ciphertext CLOB NOT NULL,
    iv VARCHAR(64) NOT NULL,
    version INTEGER NOT NULL
);
CREATE INDEX idx_registry_credentials_cluster ON registry_credentials(cluster_id);
