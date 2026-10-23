package io.kubefactory.persistence;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ClusterRestoreSnapshotMigrationTest {
    @Test
    void upgradesInstalledComponentRowsAndAllowsLifecycleStatesWithoutWeakeningTheCheck() throws Exception {
        String url = "jdbc:h2:mem:component-state-v18;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
        Flyway.configure().dataSource(url, "sa", "").target("15").load().migrate();
        try (Connection connection = DriverManager.getConnection(url, "sa", "")) {
            execute(connection, "INSERT INTO clusters (id, name, status) VALUES (1, 'component-cluster', 'installed')");
            execute(connection, "INSERT INTO jobs (id, cluster_id, job_type, status) VALUES (10, 1, 'install', 'success')");
            execute(connection, "INSERT INTO cluster_component_states (cluster_id, component_key, status, last_job_id) "
                    + "VALUES (1, 'traefik', 'installed', 10)");
        }
        Flyway.configure().dataSource(url, "sa", "").target("18").load().migrate();
        try (Connection connection = DriverManager.getConnection(url, "sa", "")) {
            try (var statement = connection.createStatement();
                    var result = statement.executeQuery("SELECT status, last_job_id, previous_status "
                            + "FROM cluster_component_states WHERE cluster_id = 1 AND component_key = 'traefik'")) {
                assertThat(result.next()).isTrue();
                assertThat(result.getString(1)).isEqualTo("installed");
                assertThat(result.getLong(2)).isEqualTo(10);
                assertThat(result.getString(3)).isNull();
            }
            execute(connection, "UPDATE cluster_component_states SET status = 'uninstalling', "
                    + "previous_status = 'installed', previous_job_id = 10, previous_error_code = NULL");
            execute(connection, "UPDATE cluster_component_states SET status = 'reinstalling'");
            assertThatThrownBy(() -> execute(connection, "UPDATE cluster_component_states SET status = 'unknown'"))
                    .isInstanceOf(SQLException.class);
        }
    }

    @Test
    void upgradesV15WithoutRewritingInstallEvidenceAndRequiresOneAuditedRowPerRestoreJob() throws Exception {
        String url = "jdbc:h2:mem:restore-audit-v17;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
        Flyway.configure().dataSource(url, "sa", "").target("15").load().migrate();
        try (Connection connection = DriverManager.getConnection(url, "sa", "")) {
            execute(connection, "INSERT INTO clusters (id, name, status) VALUES (1, 'restore-cluster', 'installed')");
            execute(connection, "INSERT INTO jobs (id, cluster_id, job_type, status) VALUES (10, 1, 'install', 'success')");
            execute(connection, "INSERT INTO installation_snapshots (job_id, cluster_id, snapshot_json) VALUES (10, 1, '{\"original\":true}')");
        }
        Flyway.configure().dataSource(url, "sa", "").target("17").load().migrate();
        try (Connection connection = DriverManager.getConnection(url, "sa", "")) {
            execute(connection, "INSERT INTO jobs (id, cluster_id, job_type, status) VALUES (11, 1, 'restore', 'pending')");
            execute(connection, "INSERT INTO cluster_restore_snapshots (job_id, cluster_id, source_install_job_id, snapshot_json) "
                    + "VALUES (11, 1, 10, '{\"sha256\":\"pinned\"}')");
            try (var statement = connection.createStatement();
                    var result = statement.executeQuery("SELECT source_install_job_id, snapshot_json, created_at FROM cluster_restore_snapshots WHERE job_id = 11")) {
                assertThat(result.next()).isTrue();
                assertThat(result.getLong(1)).isEqualTo(10L);
                assertThat(result.getString(2)).isEqualTo("{\"sha256\":\"pinned\"}");
                assertThat(result.getTimestamp(3)).isNotNull();
            }
            try (var statement = connection.createStatement();
                    var result = statement.executeQuery("SELECT snapshot_json FROM installation_snapshots WHERE job_id = 10")) {
                assertThat(result.next()).isTrue();
                assertThat(result.getString(1)).isEqualTo("{\"original\":true}");
            }
            assertThatThrownBy(() -> execute(connection,
                    "INSERT INTO cluster_restore_snapshots (job_id, cluster_id, source_install_job_id, snapshot_json) VALUES (11, 1, 10, '{}')"))
                    .isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> execute(connection,
                    "INSERT INTO cluster_restore_snapshots (job_id, cluster_id, source_install_job_id, snapshot_json) VALUES (999, 1, 10, '{}')"))
                    .isInstanceOf(SQLException.class);
            execute(connection, "DELETE FROM jobs WHERE id = 11");
            try (var statement = connection.createStatement();
                    var result = statement.executeQuery("SELECT COUNT(*) FROM cluster_restore_snapshots")) {
                assertThat(result.next()).isTrue();
                assertThat(result.getInt(1)).isZero();
            }
        }
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement()) { statement.executeUpdate(sql); }
    }
}
