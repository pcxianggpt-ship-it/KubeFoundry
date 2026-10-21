package io.kubefoundry.ssh;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.digest.BuiltinDigests;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Explicit opt-in, read-only acceptance against operator-supplied SSH hosts. */
@EnabledIfEnvironmentVariable(named = "KF_ACCEPTANCE_SSH_HOSTS", matches = ".+")
class SshStreamingAcceptanceTest {

    @Test
    void deliversRealRemoteOutputBeforeCompletionAndRetainsTimeoutOutput() throws Exception {
        Map<String, List<String>> fingerprints = new ObjectMapper().readValue(
                required("KF_ACCEPTANCE_SSH_FINGERPRINTS"), new TypeReference<>() { });
        char[] password = required("KF_ACCEPTANCE_SSH_PASSWORD").toCharArray();
        try {
            for (String host : required("KF_ACCEPTANCE_SSH_HOSTS").split(",")) {
                List<String> accepted = fingerprints.get(host);
                assertThat(accepted).as("pinned host fingerprints for %s", host).isNotEmpty();
                try (SshClientFactory clients = new SshClientFactory((session, address, key) ->
                        accepted.contains(KeyUtils.getFingerPrint(BuiltinDigests.sha256, key)))) {
                    SshConnectionSpec spec = new SshConnectionSpec(host, 22,
                            required("KF_ACCEPTANCE_SSH_USER"), Duration.ofSeconds(8), Duration.ofSeconds(8));
                    try (SshSession session = clients.connectWithPassword(spec, password)) {
                        SshService service = new SshService();
                        Map<String, StringBuffer> output = new ConcurrentHashMap<>();
                        AtomicLong firstOutput = new AtomicLong();
                        SshCommandResult result = service.executeStreaming(session,
                                "printf 'KF_STREAM_BEGIN\\n'; sleep 2; "
                                        + "printf 'KF_STREAM_STDERR\\n' >&2; printf '中文尾行'",
                                Duration.ofSeconds(10), (stream, text) -> {
                                    firstOutput.compareAndSet(0, System.nanoTime());
                                    output.computeIfAbsent(stream, ignored -> new StringBuffer()).append(text);
                                });
                        long completed = System.nanoTime();
                        assertThat(result.exitCode()).isZero();
                        assertThat(completed - firstOutput.get()).isGreaterThan(Duration.ofSeconds(1).toNanos());
                        assertThat(output.get("stdout").toString()).isEqualTo("KF_STREAM_BEGIN\n中文尾行");
                        assertThat(output.get("stderr").toString()).isEqualTo("KF_STREAM_STDERR\n");

                        StringBuffer timedOutput = new StringBuffer();
                        assertThatThrownBy(() -> service.executeStreaming(session,
                                "printf 'KF_STREAM_BEFORE_TIMEOUT\\n'; sleep 3",
                                Duration.ofSeconds(1), (stream, text) -> timedOutput.append(text)))
                                .isInstanceOf(SshCommandTimeoutException.class);
                        assertThat(timedOutput.toString()).contains("KF_STREAM_BEFORE_TIMEOUT");
                    }
                }
            }
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("缺少验收环境变量: " + name);
        return value;
    }
}
