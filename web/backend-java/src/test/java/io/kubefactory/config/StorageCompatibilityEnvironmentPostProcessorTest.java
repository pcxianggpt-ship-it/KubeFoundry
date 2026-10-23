package io.kubefactory.config;

import io.kubefactory.credential.AesGcmCredentialCipher;
import io.kubefactory.credential.CredentialConfiguration;
import io.kubefactory.credential.EncryptedCredential;
import io.kubefactory.credential.MasterKeyProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.DriverManager;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.data.jpa.JpaRepositoriesAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledOnOs(OS.LINUX)
class StorageCompatibilityEnvironmentPostProcessorTest {
    @TempDir Path directory;
    final StorageCompatibilityEnvironmentPostProcessor processor = new StorageCompatibilityEnvironmentPostProcessor();

    @Test
    void freshInstallSelectsNewNameAndInitializesItsOnlyKeyBeforeAnyDatabaseIsCreated() throws Exception {
        MockEnvironment environment = environment();
        processor.postProcessEnvironment(environment, null);
        assertThat(environment.getProperty("spring.datasource.url")).endsWith("/kubefactory;MODE=PostgreSQL");
        assertThat(Files.getPosixFilePermissions(directory.resolve("secrets")))
                .isEqualTo(PosixFilePermissions.fromString("rwx------"));
        assertThat(Files.getPosixFilePermissions(directory.resolve("secrets/master.key")))
                .isEqualTo(PosixFilePermissions.fromString("rw-------"));
        assertThat(Files.exists(directory.resolve("kubefactory.mv.db"))).isFalse();
    }

    @Test
    void bootReusesRealHistoricalH2DataFlywayHistoryAndOriginalEncryptedCredentials() throws Exception {
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        var cipher = new AesGcmCredentialCipher(new MasterKeyProvider().loadOrCreate(directory));
        EncryptedCredential encrypted = cipher.encrypt("历史SSH凭据".toCharArray());
        byte[] originalKey = Files.readAllBytes(directory.resolve("secrets/master.key"));
        String legacyUrl = "jdbc:h2:file:" + directory.resolve("kubefoundry") + ";MODE=PostgreSQL";
        Flyway.configure().dataSource(legacyUrl, "sa", "").load().migrate();
        try (var connection = DriverManager.getConnection(legacyUrl, "sa", "")) {
            connection.createStatement().execute("create table rename_legacy_probe (ciphertext clob, iv varchar(64), version integer)");
            try (var insert = connection.prepareStatement("insert into rename_legacy_probe values (?, ?, ?)")) {
                insert.setString(1, encrypted.ciphertext());
                insert.setString(2, encrypted.iv());
                insert.setInt(3, encrypted.version());
                insert.executeUpdate();
            }
        }
        SpringApplication application = new SpringApplication(ProbeConfiguration.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setLogStartupInfo(false);
        try (var context = application.run("--kubefactory.data-dir=" + directory,
                "--logging.file.name=" + directory.resolve("startup.log"), "--spring.main.banner-mode=off")) {
            JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
            assertThat(jdbc.queryForObject("select ciphertext from rename_legacy_probe", String.class))
                    .isEqualTo(encrypted.ciphertext());
            assertThat(jdbc.queryForObject("select count(*) from \"flyway_schema_history\" where \"success\"=true", Integer.class))
                    .isGreaterThan(20);
            assertThat(context.getEnvironment().getProperty("spring.datasource.url"))
                    .contains("/kubefoundry;MODE=PostgreSQL;IFEXISTS=TRUE");
            assertThat(context.getBean(AesGcmCredentialCipher.class).decrypt(encrypted)).isEqualTo("历史SSH凭据".toCharArray());
        }
        assertThat(Files.readAllBytes(directory.resolve("secrets/master.key"))).isEqualTo(originalKey);
        assertThat(Files.exists(directory.resolve("kubefactory.mv.db"))).isFalse();
    }

    @Test
    void preservesExplicitDatasourceEvenWhenBothNamesExist() throws Exception {
        Files.createFile(directory.resolve("kubefoundry.mv.db"));
        Files.createFile(directory.resolve("kubefactory.mv.db"));
        MockEnvironment environment = environment().withProperty("spring.datasource.url", "jdbc:h2:mem:explicit");
        processor.postProcessEnvironment(environment, null);
        assertThat(environment.getProperty("spring.datasource.url")).isEqualTo("jdbc:h2:mem:explicit");
        assertThat(Files.exists(directory.resolve("secrets"))).isFalse();
        assertThatThrownBy(() -> new CredentialConfiguration().credentialCipher(directory.toString(), false))
                .isInstanceOf(IllegalStateException.class);
        assertThat(Files.exists(directory.resolve("secrets"))).isFalse();
    }

    @Test
    void refusesAmbiguousDatabasesAndMissingHistoricalKeyWithoutCreatingAnything() throws Exception {
        Files.createFile(directory.resolve("kubefoundry.mv.db"));
        assertThatThrownBy(() -> processor.postProcessEnvironment(environment(), null)).isInstanceOf(IllegalStateException.class);
        assertThat(Files.exists(directory.resolve("secrets"))).isFalse();
        Files.createFile(directory.resolve("kubefactory.mv.db"));
        assertThatThrownBy(() -> processor.postProcessEnvironment(environment(), null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("同时存在");
        assertThat(Files.exists(directory.resolve("secrets"))).isFalse();
    }

    @Test
    void refusesSymbolicLinkDatabaseInsteadOfFollowingIt() throws Exception {
        Path outside = Files.createFile(directory.resolve("outside.mv.db"));
        Files.createSymbolicLink(directory.resolve("kubefoundry.mv.db"), outside);
        assertThatThrownBy(() -> processor.postProcessEnvironment(environment(), null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("符号链接");
        assertThat(Files.exists(directory.resolve("secrets"))).isFalse();
    }

    @Test
    void explicitHistoricalUrlAndExistingNewDatabaseBothRequireOriginalKey() throws Exception {
        Files.createFile(directory.resolve("kubefoundry.mv.db"));
        String explicit = "jdbc:h2:file:" + directory.resolve("kubefoundry") + ";MODE=PostgreSQL";
        MockEnvironment legacy = environment().withProperty("spring.datasource.url", explicit);
        assertThatThrownBy(() -> processor.postProcessEnvironment(legacy, null)).isInstanceOf(IllegalStateException.class);
        assertThat(legacy.getProperty("spring.datasource.url")).isEqualTo(explicit);
        assertThat(Files.exists(directory.resolve("secrets"))).isFalse();
        Files.delete(directory.resolve("kubefoundry.mv.db"));
        Files.createFile(directory.resolve("kubefactory.mv.db"));
        assertThatThrownBy(() -> processor.postProcessEnvironment(environment(), null)).isInstanceOf(IllegalStateException.class);
        assertThat(Files.exists(directory.resolve("secrets"))).isFalse();
        new MasterKeyProvider().loadOrCreate(directory);
        String currentUrl = "jdbc:h2:file:" + directory.resolve("kubefactory") + ";MODE=PostgreSQL";
        MockEnvironment current = environment().withProperty("spring.datasource.url", currentUrl);
        processor.postProcessEnvironment(current, null);
        assertThat(current.getProperty("spring.datasource.url")).isEqualTo(currentUrl);
        assertThat(current.getProperty("kubefactory.storage.require-existing-master-key")).isEqualTo("true");
    }

    @Test
    void retainsLegacyExplicitConfigurationButNewExplicitPropertyWins() {
        MockEnvironment environment = environment();
        environment.getPropertySources().addFirst(new MapPropertySource("legacy-command-line", Map.of(
                "kubefoundry.project-dir", "/old/project", "kubefoundry.data-dir", directory.toString())));
        environment.getPropertySources().addLast(new MapPropertySource("application-defaults", Map.of(
                "kubefactory.project-dir", "/new/default")));
        processor.postProcessEnvironment(environment, null);
        assertThat(environment.getProperty("kubefactory.project-dir")).isEqualTo("/old/project");
        MockEnvironment overridden = environment();
        overridden.getPropertySources().addFirst(new MapPropertySource("both-command-line", Map.of(
                "kubefoundry.project-dir", "/old/project", "kubefactory.project-dir", "/explicit/new")));
        processor.postProcessEnvironment(overridden, null);
        assertThat(overridden.getProperty("kubefactory.project-dir")).isEqualTo("/explicit/new");
    }

    private MockEnvironment environment() { return new MockEnvironment().withProperty("kubefactory.data-dir", directory.toString()); }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {HibernateJpaAutoConfiguration.class, JpaRepositoriesAutoConfiguration.class})
    @Import(CredentialConfiguration.class)
    static class ProbeConfiguration { }
}
