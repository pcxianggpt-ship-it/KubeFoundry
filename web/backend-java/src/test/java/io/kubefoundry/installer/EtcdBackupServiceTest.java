package io.kubefoundry.installer;

import io.kubefoundry.cluster.Node;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class EtcdBackupServiceTest {
    @Test
    void acceptsOnlyTheManagedProtocolAndStrictUtcTimestamp() {
        Node node = mock(Node.class);
        when(node.getId()).thenReturn(10L);
        when(node.getHostname()).thenReturn("cp-a");
        String digest = "a".repeat(64);
        var values = EtcdBackupService.parse(node, "login banner\n"
                + "__KF_BACKUP__kubefoundry-etcd-20261016T010203Z.db|4096|42|" + digest + "|verified\n"
                + "__KF_BACKUP__kubefoundry-etcd-20261015T010203Z.db|0|0||invalid\n"
                + "__KF_BACKUP__../../etc/shadow|4096|42|" + digest + "|verified\n"
                + "__KF_BACKUP__kubefoundry-etcd-20261332T010203Z.db|4096|42|" + digest + "|verified\n"
                + "__KF_BACKUP__kubefoundry-etcd-20261016T010204Z.db|4096|42|secret|verified\n");
        assertThat(values).hasSize(3);
        assertThat(values.get(0).createdAt()).isEqualTo("2026-10-16T01:02:03Z");
        assertThat(values.get(0).revision()).isEqualTo(42);
        assertThat(values.get(0).sha256()).isEqualTo(digest);
        assertThat(values.get(1).integrity()).isEqualTo("invalid");
        assertThat(values.get(2).integrity()).isEqualTo("invalid");
        assertThat(values.get(2).sha256()).isEmpty();
    }
}
