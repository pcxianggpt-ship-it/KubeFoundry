package io.kubefoundry.installer;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExternalRegistryTest {

    @Test
    void canonicalizesOriginsAndPreservesIndependentTlsOptions() {
        List<ExternalRegistry> entries = ExternalRegistry.parse(List.of(
                Map.of("address", "HTTP://Mirror.Example:80"),
                Map.of("address", "https://secure.example:5443", "skip_verify", true),
                Map.of("address", "https://verified.example:443", "skip_verify", false)));
        assertThat(entries).extracting(ExternalRegistry::address)
                .containsExactly("http://mirror.example:80", "https://secure.example:5443", "https://verified.example:443");
        assertThat(entries).extracting(ExternalRegistry::skipVerify).containsExactly(false, true, false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"registry.example", "ftp://registry.example", "https://registry.example/",
            "https://registry.example/project", "https://registry.example/../other", "https://registry.example/%2e%2e",
            "https://user:password@registry.example", "https://registry.example?token=value", "https://registry.example#part",
            "https://registry.example:0", "https://registry.example:65536", "https://registry.example:",
            "https://registry.example\n[other]", "https://registry.example\"", "https://$(touch-x)",
            "https://999.2.3.4", "https://registry..example", "https://-registry.example", " https://registry.example"})
    void rejectsUnsafeOrNonOriginAddresses(String address) {
        assertThatThrownBy(() -> new ExternalRegistry(address, false)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsCredentialsUnknownFieldsInvalidFlagsAndDuplicateNamespaces() {
        for (Object input : List.of(
                List.of(Map.of("address", "https://example", "username", "user")),
                List.of(Map.of("address", "https://example", "skip_verify", "true")),
                List.of(Map.of("address", "http://example", "skip_verify", true)),
                List.of(Map.of("address", "https://EXAMPLE"), Map.of("address", "http://example")))) {
            assertThatThrownBy(() -> ExternalRegistry.parse(input)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void snapshotsFreezeRegistriesAndHistoricalAdvancedSettingsRemainCompatible() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        RuntimeSettings settings = new RuntimeSettings(Map.of(), Map.of(), Map.of("external_registries",
                List.of(Map.of("address", "https://mirror.example", "skip_verify", true))));
        var snapshot = InstallationSnapshotPayload.RuntimeConfiguration.from(settings);
        var restored = mapper.readValue(mapper.writeValueAsString(snapshot),
                InstallationSnapshotPayload.RuntimeConfiguration.class);
        assertThat(restored.toRuntimeSettings().externalRegistries())
                .containsExactly(new ExternalRegistry("https://mirror.example", true));
        var historical = mapper.readValue("{\"paths\":{},\"env\":{},\"advanced\":{\"enable_ipv6_dual_stack\":false}}",
                InstallationSnapshotPayload.RuntimeConfiguration.class);
        assertThat(historical.toRuntimeSettings().externalRegistries()).isEmpty();
        assertThat(new RuntimeSettings(Map.of(), Map.of(), Map.of("external_registries", List.of())).advanced())
                .isEmpty();
    }

    @Test
    void preservesLiteralIpv6NamespacesUsedByImageReferences() {
        assertThat(new ExternalRegistry("https://[2001:DB8::1]:5443", false).address())
                .isEqualTo("https://[2001:db8::1]:5443");
        assertThat(ExternalRegistry.parse(List.of(
                Map.of("address", "https://[2001:db8::1]"),
                Map.of("address", "https://[2001:db8:0:0:0:0:0:1]"))))
                .hasSize(2);
        assertThat(ExternalRegistry.parse(List.of(
                Map.of("address", "https://example:443"), Map.of("address", "https://example"))))
                .hasSize(2);
    }
}
