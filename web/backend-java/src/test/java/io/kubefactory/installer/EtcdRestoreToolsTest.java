package io.kubefactory.installer;

import io.kubefactory.ssh.SshCommandResult;
import io.kubefactory.ssh.SshService;
import io.kubefactory.ssh.SshSession;
import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EtcdRestoreToolsTest {
    @Test
    void stagesBundledYqForInspectionAndAlwaysCleansItsGeneratedDirectory() throws Exception {
        SshService ssh = mock(SshService.class);
        SshSession session = mock(SshSession.class);
        EtcdRestoreScripts scripts = mock(EtcdRestoreScripts.class);
        when(scripts.yq("amd64")).thenReturn(Path.of("tools/yq_linux_amd64"));
        when(ssh.execute(eq(session), anyString(), any())).thenReturn(new SshCommandResult(0, "", ""));
        var tools = new EtcdRestoreTools(ssh, scripts);
        String directory;
        try (var stage = tools.inspection(session, "amd64")) {
            directory = stage.directory();
            assertThat(directory).matches("/var/lib/kubefactory/etcd-inspect/[a-f0-9-]{36}");
            verify(ssh).upload(session, Path.of("tools/yq_linux_amd64"), directory + "/yq");
        }
        ArgumentCaptor<String> commands = ArgumentCaptor.forClass(String.class);
        verify(ssh, times(3)).execute(eq(session), commands.capture(), any());
        assertThat(commands.getAllValues().get(0)).contains("mkdir -p -m 0700", "stat -c %u", "0022", "! -L");
        assertThat(commands.getAllValues().get(1)).contains("chmod 0700", "chmod 0755");
        assertThat(commands.getAllValues().get(2)).contains("rm -rf --one-file-system", directory, "stat -c %u");
    }

    @Test
    void failedInspectionKeepsPrimaryExceptionWhenCleanupAlsoFails() throws Exception {
        SshService ssh = mock(SshService.class);
        SshSession session = mock(SshSession.class);
        EtcdRestoreScripts scripts = mock(EtcdRestoreScripts.class);
        when(scripts.yq("amd64")).thenReturn(Path.of("tools/yq_linux_amd64"));
        when(ssh.execute(eq(session), anyString(), any())).thenReturn(
                new SshCommandResult(0, "", ""), new SshCommandResult(0, "", ""), new SshCommandResult(1, "", ""));
        IOException primary = new IOException("inspection failed");
        assertThatThrownBy(() -> {
            try (var stage = new EtcdRestoreTools(ssh, scripts).inspection(session, "amd64")) {
                throw primary;
            }
        }).isSameAs(primary).satisfies(error -> assertThat(error.getSuppressed()).hasSize(1));
    }

    @Test
    void retainsJobToolsAndUsesOnlyTheRequestedBundledArchitecture() throws Exception {
        SshService ssh = mock(SshService.class);
        SshSession session = mock(SshSession.class);
        EtcdRestoreScripts scripts = mock(EtcdRestoreScripts.class);
        when(scripts.yq("arm64")).thenReturn(Path.of("tools/yq_linux_arm64"));
        when(scripts.tool("arm64")).thenReturn(Path.of("tools/etcdutl-arm64"));
        when(ssh.execute(eq(session), anyString(), any())).thenReturn(new SshCommandResult(0, "", ""));
        try (var stage = new EtcdRestoreTools(ssh, scripts).job(session, "arm64", 99L)) {
            verify(ssh).upload(session, Path.of("tools/yq_linux_arm64"), stage.directory() + "/yq");
            verify(ssh).upload(session, Path.of("tools/etcdutl-arm64"), stage.etcdutl());
        }
        verify(ssh, times(2)).execute(eq(session), anyString(), any());
    }

    @Test
    void unsafeRootDirectoryNeverReceivesUploadedExecutables() throws Exception {
        SshService ssh = mock(SshService.class);
        SshSession session = mock(SshSession.class);
        EtcdRestoreScripts scripts = mock(EtcdRestoreScripts.class);
        when(ssh.execute(eq(session), anyString(), any())).thenReturn(new SshCommandResult(73, "", ""));
        assertThatThrownBy(() -> new EtcdRestoreTools(ssh, scripts).job(session, "amd64", 99L))
                .isInstanceOf(IOException.class).hasMessageContaining("目录不安全");
        verify(ssh, never()).upload(any(), any(), anyString());
    }
}
