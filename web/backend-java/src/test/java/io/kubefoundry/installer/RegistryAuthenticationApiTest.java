package io.kubefoundry.installer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.kubefoundry.cluster.Cluster;
import io.kubefoundry.cluster.ClusterRepository;
import io.kubefoundry.cluster.Node;
import io.kubefoundry.cluster.NodeRepository;
import io.kubefoundry.credential.RegistryCredentialRepository;
import io.kubefoundry.credential.RegistryCredentialService;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:registry-auth-api;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=validate"
})
@AutoConfigureMockMvc
class RegistryAuthenticationApiTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired ClusterRepository clusters;
    @Autowired ClusterSettingsService settings;
    @Autowired NodeRepository nodes;
    @Autowired InstallationSnapshotService snapshots;
    @Autowired RegistryCredentialService credentials;
    @Autowired RegistryCredentialRepository credentialRepository;
    @Autowired JdbcTemplate jdbc;

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from app_settings");
        clusters.deleteAll();
    }

    @Test
    void savesReadsRetainsReplacesAndDisablesAuthenticationWithoutExposingSecrets() throws Exception {
        long id = create("registry-auth-lifecycle");
        ExternalRegistry initial = registry(id);
        String stored = jdbc.queryForObject("select setting_value from cluster_settings where cluster_id=? and setting_key='advanced'",
                String.class, id);
        assertThat(stored).contains(initial.credentialRef()).doesNotContain("registry-user", "p@ssword", "username", "password", "ciphertext");
        String ciphertext = jdbc.queryForObject("select ciphertext from registry_credentials where id=?", String.class, initial.credentialRef());
        assertThat(ciphertext).doesNotContain("registry-user", "p@ssword");
        for (String url : List.of("/api/clusters/" + id, "/api/clusters", "/api/clusters/" + id + "/settings")) {
            assertPublic(mvc.perform(get(url)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        }
        update(id, Map.of("description", "list omitted"));
        assertThat(registry(id).credentialRef()).isEqualTo(initial.credentialRef());
        update(id, Map.of("external_registries", List.of(Map.of(
                "address", "https://REGISTRY.example:5443", "skip_verify", true, "auth_enabled", true))));
        assertThat(registry(id)).isEqualTo(new ExternalRegistry(initial.address(), true, initial.credentialRef()));
        update(id, Map.of("external_registries", List.of(Map.of(
                "address", initial.address(), "auth_enabled", true, "has_credentials", false,
                "username", "replacement", "password", "new-password"))));
        assertThat(registry(id).credentialRef()).isNotEqualTo(initial.credentialRef());
        assertThat(credentialRepository.count()).isEqualTo(2);
        update(id, Map.of("external_registries", List.of(Map.of("address", initial.address(), "auth_enabled", false))));
        assertThat(registry(id).credentialRef()).isEmpty();
        assertThat(credentialRepository.count()).isEqualTo(2);
        update(id, Map.of("external_registries", List.of()));
        assertThat(settings.externalRegistries(id)).isEmpty();
        mvc.perform(delete("/api/clusters/{id}", id)).andExpect(status().isNoContent());
        assertThat(credentialRepository.count()).isZero();
    }

    @Test
    void rejectsPartialInvalidAndCrossOriginCredentialsAndRollsBackTheEntireUpdate() throws Exception {
        long id = create("registry-auth-rollback");
        ExternalRegistry initial = registry(id);
        List<Map<String, Object>> invalid = List.of(
                Map.of("address", initial.address(), "auth_enabled", true, "username", "only-user"),
                Map.of("address", initial.address(), "auth_enabled", true, "username", "x:y", "password", "secret-marker"),
                Map.of("address", initial.address(), "auth_enabled", true, "username", "bad\nuser", "password", "secret-marker"),
                Map.of("address", initial.address(), "auth_enabled", true, "username", "user", "password", "\u0085secret-marker"),
                Map.of("address", initial.address(), "auth_enabled", false, "username", "user", "password", "secret-marker"),
                Map.of("address", "http://registry.example:5443", "auth_enabled", true),
                Map.of("address", "https://other.example", "auth_enabled", true),
                Map.of("address", "https://other.example"),
                Map.of("address", initial.address(), "credential_ref", initial.credentialRef()));
        for (Map<String, Object> entry : invalid) {
            String error = mvc.perform(put("/api/clusters/{id}", id).contentType(MediaType.APPLICATION_JSON)
                    .content(mapper.writeValueAsBytes(Map.of("name", "should-roll-back", "external_registries", List.of(entry)))))
                    .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
            assertThat(error).doesNotContain("secret-marker", "bad\\nuser", "only-user", initial.credentialRef());
            assertThat(clusters.findById(id).orElseThrow().getName()).isEqualTo("registry-auth-rollback");
            assertThat(registry(id)).isEqualTo(initial);
        }
        mvc.perform(put("/api/clusters/{id}", id).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(Map.of("external_registries", List.of(
                        Map.of("address", initial.address(), "auth_enabled", true, "username", "replacement", "password", "replacement-secret"),
                        Map.of("address", "not-an-origin"))))))
                .andExpect(status().isBadRequest());
        assertThat(credentialRepository.count()).isEqualTo(1);
        assertThat(registry(id)).isEqualTo(initial);
        mvc.perform(post("/api/clusters").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(Map.of("name", "invalid-create-roll-back", "external_registries", List.of(
                        Map.of("address", initial.address(), "auth_enabled", true, "username", "new-user", "password", "new-password"),
                        Map.of("address", "not-an-origin"))))))
                .andExpect(status().isBadRequest());
        assertThat(clusters.findAll()).extracting(Cluster::getName).doesNotContain("invalid-create-roll-back");
        assertThat(credentialRepository.count()).isEqualTo(1);
        update(id, Map.of("external_registries", List.of(Map.of("address", "http://registry.example:5443", "auth_enabled", false))));
        assertThat(registry(id).credentialRef()).isEmpty();
    }

    @Test
    void genericSettingsPreserveSameOriginButCannotInjectMigrateOrEnableAuthentication() throws Exception {
        long id = create("registry-auth-settings");
        ExternalRegistry initial = registry(id);
        JsonNode publicSettings = mapper.readTree(mvc.perform(get("/api/clusters/{id}/settings", id))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        mvc.perform(put("/api/clusters/{id}/settings", id).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(publicSettings)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.advanced.external_registries[0].auth_enabled").value(true));
        assertThat(registry(id).credentialRef()).isEqualTo(initial.credentialRef());
        settings.updateClusterSettings(id, Map.of("advanced", Map.of("external_registries",
                List.of(Map.of("address", initial.address(), "skip_verify", true)))));
        assertThat(registry(id).credentialRef()).isEqualTo(initial.credentialRef());
        settings.updateClusterSettings(id, Map.of("advanced", Map.of("enable_ipv6_dual_stack", true)));
        assertThat(registry(id).credentialRef()).isEqualTo(initial.credentialRef());
        for (Map<String, Object> row : List.of(
                Map.<String, Object>of("address", initial.address(), "credential_ref", initial.credentialRef()),
                Map.<String, Object>of("address", initial.address(), "username", "leak", "password", "secret-marker"),
                Map.<String, Object>of("address", "https://other.example"),
                Map.<String, Object>of("address", "http://registry.example:5443"))) {
            mvc.perform(put("/api/clusters/{id}/settings", id).contentType(MediaType.APPLICATION_JSON)
                    .content(mapper.writeValueAsBytes(Map.of("advanced", Map.of("external_registries", List.of(row))))))
                    .andExpect(status().isBadRequest());
        }
        assertThatThrownBy(() -> settings.updateGlobalSettings(Map.of("advanced", Map.of("external_registries",
                List.of(Map.of("address", initial.address(), "auth_enabled", true)))))).isInstanceOf(IllegalArgumentException.class);
        long anonymousId = clusters.saveAndFlush(new Cluster("registry-settings-anonymous")).getId();
        mvc.perform(put("/api/clusters/{id}/settings", anonymousId).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(Map.of("advanced", Map.of("external_registries",
                        List.of(Map.of("address", initial.address(), "auth_enabled", true)))))))
                .andExpect(status().isBadRequest());
        settings.updateClusterSettings(anonymousId, Map.of("advanced", Map.of("external_registries",
                List.of(Map.of("address", "https://anonymous.example")))));
        settings.updateClusterSettings(anonymousId, Map.of("advanced", Map.of("external_registries",
                List.of(Map.of("address", "https://moved.example")))));
        assertThat(registry(anonymousId).address()).isEqualTo("https://moved.example");
        settings.updateGlobalSettings(Map.of("advanced", Map.of("external_registries",
                List.of(Map.of("address", "https://global.example", "auth_enabled", false, "has_credentials", false)))));
        update(anonymousId, Map.of("external_registries", List.of()));
        settings.updateClusterSettings(anonymousId, Map.of("advanced", Map.of("enable_ipv6_dual_stack", true)));
        assertThat(settings.externalRegistries(anonymousId)).isEmpty();
    }

    @Test
    void temporaryTransferIsPrivateBoundToClusterAndFullOriginAndHistoricalSnapshotsKeepTheirVersion() throws Exception {
        long id = create("registry-auth-transfer");
        ExternalRegistry original = registry(id);
        Cluster cluster = clusters.findById(id).orElseThrow();
        Node node = new Node(cluster);
        node.update("cp", "10.0.0.1", "", "control_plane", "root", 22);
        node = nodes.saveAndFlush(node);
        RuntimeSettings runtime = settings.runtimeSettings(cluster, node);
        String fullSnapshot = mapper.writeValueAsString(snapshots.previewPayload(cluster, List.of(node)));
        assertThat(fullSnapshot).contains(original.credentialRef())
                .doesNotContain("username", "password", "ciphertext", "p@ssword", "registry-user");
        var snapshot = InstallationSnapshotPayload.RuntimeConfiguration.from(runtime);
        String serialized = mapper.writeValueAsString(snapshot);
        assertThat(serialized).contains(original.credentialRef()).doesNotContain("username", "password", "ciphertext", "p@ssword", "registry-user");
        var restored = mapper.readValue(serialized, InstallationSnapshotPayload.RuntimeConfiguration.class).toRuntimeSettings();
        update(id, Map.of("external_registries", List.of(Map.of("address", original.address(), "auth_enabled", true,
                "username", "new-user", "password", "new-password"))));
        Path file = credentials.createAuthenticationFile(id, restored.externalRegistries());
        try {
            assertThat(Files.getPosixFilePermissions(file)).isEqualTo(PosixFilePermissions.fromString("rw-------"));
            assertThat(Files.getPosixFilePermissions(file.getParent())).isEqualTo(PosixFilePermissions.fromString("rwx------"));
            assertThat(file.toString()).doesNotContain("data/jobs");
            assertThat(Files.readString(file)).isEqualTo("registry.example:5443\t"
                    + Base64.getEncoder().encodeToString("registry-user:p@ssword".getBytes(StandardCharsets.UTF_8)) + "\n");
        } finally {
            RegistryCredentialService.deleteAuthenticationFile(file);
        }
        assertThat(Files.exists(file.getParent())).isFalse();
        long otherId = clusters.saveAndFlush(new Cluster("registry-auth-other-cluster")).getId();
        assertThatThrownBy(() -> credentials.createAuthenticationFile(otherId, List.of(original)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> credentials.createAuthenticationFile(id, List.of(
                new ExternalRegistry("http://registry.example:5443", false, original.credentialRef()))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(credentials.createAuthenticationFile(id, List.of(new ExternalRegistry("https://anonymous.example", false))))
                .isNull();
    }

    @Test
    void installationLockRejectsCredentialsBeforeAnyVersionIsStored() throws Exception {
        long id = create("registry-auth-locked");
        Cluster cluster = clusters.findById(id).orElseThrow();
        cluster.markInstallationStarted();
        clusters.saveAndFlush(cluster);
        mvc.perform(put("/api/clusters/{id}", id).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(Map.of("external_registries", List.of(Map.of(
                        "address", "https://other.example", "auth_enabled", true, "username", "new-user", "password", "new-password"))))))
                .andExpect(status().isConflict());
        assertThat(credentialRepository.count()).isEqualTo(1);
    }

    private long create(String name) throws Exception {
        String response = mvc.perform(post("/api/clusters").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(Map.of("name", name, "external_registries", List.of(Map.of(
                        "address", "https://REGISTRY.example:5443", "auth_enabled", true,
                        "username", "registry-user", "password", "p@ssword"))))))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.external_registries[0].auth_enabled").value(true))
                .andExpect(jsonPath("$.external_registries[0].has_credentials").value(true))
                .andReturn().getResponse().getContentAsString();
        assertPublic(response);
        return mapper.readTree(response).path("id").asLong();
    }

    private void update(long id, Map<String, Object> request) throws Exception {
        assertPublic(mvc.perform(put("/api/clusters/{id}", id).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(request))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
    }

    private ExternalRegistry registry(long id) { return settings.externalRegistries(id).get(0); }

    private void assertPublic(String response) throws Exception {
        assertThat(response).doesNotContain("\"username\"", "\"password\"", "credential_ref", "ciphertext", "p@ssword", "registry-user");
        JsonNode data = mapper.readTree(response);
        assertThat(data).isNotNull();
    }
}
