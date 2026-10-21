ALTER TABLE cluster_component_states ADD COLUMN previous_status VARCHAR(32);
ALTER TABLE cluster_component_states ADD COLUMN previous_job_id BIGINT;
ALTER TABLE cluster_component_states ADD COLUMN previous_error_code VARCHAR(128);
ALTER TABLE cluster_component_states DROP CONSTRAINT ck_cluster_component_states_status;
ALTER TABLE cluster_component_states ADD CONSTRAINT ck_cluster_component_states_status
    CHECK (status IN ('not_installed', 'installing', 'installed', 'failed', 'uninstalling', 'reinstalling'));
