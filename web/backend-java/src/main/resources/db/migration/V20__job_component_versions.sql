CREATE TABLE job_component_versions (
    job_id BIGINT PRIMARY KEY REFERENCES jobs(id) ON DELETE CASCADE,
    planned_json CLOB NOT NULL,
    rows_json CLOB NOT NULL,
    collected_at TIMESTAMP NOT NULL,
    message VARCHAR(256) NOT NULL
);
