package io.kubefactory.installer;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.kubefactory.cluster.Cluster;
import io.kubefactory.cluster.ClusterRepository;
import io.kubefactory.cluster.Node;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:external-registry;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=validate"
})
@AutoConfigureMockMvc
@Transactional
class ExternalRegistryConfigurationTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired ClusterRepository clusters;
    @Autowired ClusterSettingsService settings;

    @Test
    void clusterApiPersistsCanonicalConfigurationAndRendersItForEveryNode() throws Exception {
        String created = mvc.perform(post("/api/clusters").contentType(MediaType.APPLICATION_JSON).content("""
                {"name":"external-registry-api","external_registries":[
                  {"address":"http://mirror.example:5001","skip_verify":false},
                  {"address":"https://SECURE.example:5443","skip_verify":true}]}
                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.external_registries[1].address").value("https://secure.example:5443"))
                .andReturn().getResponse().getContentAsString();
        long id = mapper.readTree(created).path("id").asLong();
        settings.updateClusterSettings(id, Map.of("advanced", Map.of(
                "enable_ipv6_dual_stack", true,
                "external_registries", List.of(Map.of("address", "https://secure.example:5443", "skip_verify", true)))));
        mvc.perform(put("/api/clusters/{id}", id).contentType(MediaType.APPLICATION_JSON).content("""
                {"external_registries":[{"address":"https://verified.example","skip_verify":false}]}
                """))
                .andExpect(status().isOk()).andExpect(jsonPath("$.external_registries[0].skip_verify").value(false));
        Cluster cluster = clusters.findById(id).orElseThrow();
        Node node = new Node(cluster);
        node.update("cp-1", "10.0.0.1", "", "control_plane", "root", 22);
        RuntimeSettings runtime = settings.runtimeSettings(cluster, node);
        assertThat(runtime.dualStackEnabled()).isTrue();
        assertThat(new RuntimeEnvRenderer().render(cluster, List.of(node), node, runtime))
                .contains("export KF_EXTERNAL_REGISTRIES='https://verified.example\tfalse'");
        mvc.perform(get("/api/clusters/{id}", id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.external_registries[0].address").value("https://verified.example"));
        mvc.perform(put("/api/clusters/{id}", id).contentType(MediaType.APPLICATION_JSON)
                .content("{\"external_registries\":[]}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.external_registries").isEmpty());
    }

    @Test
    void rejectsInvalidRegistrySettingsThroughBothApisAndRespectsTheConfigurationLock() throws Exception {
        Cluster cluster = clusters.saveAndFlush(new Cluster("external-registry-locked"));
        mvc.perform(put("/api/clusters/{id}", cluster.getId()).contentType(MediaType.APPLICATION_JSON).content("""
                {"external_registries":[{"address":"https://user:pass@example"}]}
                """))
                .andExpect(status().isBadRequest());
        mvc.perform(put("/api/clusters/{id}/settings", cluster.getId()).contentType(MediaType.APPLICATION_JSON).content("""
                {"advanced":{"external_registries":[{"address":"https://example","credential":"secret"}]}}
                """))
                .andExpect(status().isBadRequest());
        cluster.markInstallationStarted();
        clusters.saveAndFlush(cluster);
        mvc.perform(put("/api/clusters/{id}", cluster.getId()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"external_registries\":[]}"))
                .andExpect(status().isConflict());
    }
}
