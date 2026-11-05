package io.kubefactory.installer;

import io.kubefactory.ssh.SshCommandResult;
import io.kubefactory.ssh.SshService;
import io.kubefactory.ssh.SshSession;
import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EtcdRestoreToolsTest {
    @Test
    void retainsJobToolsAndUsesOnlyTheRequestedBundledArchitecture() throws Exception {
        SshService ssh = mock(SshService.class);
        SshSession session = mock(SshSession.class);
        EtcdRestoreScripts scripts = mock(EtcdRestoreScripts.class);
        when(scripts.yq("arm64")).thenReturn(Path.of("tools/yq_linux_arm64"));
        when(scripts.tool("arm64")).thenReturn(Path.of("tools/etcdutl-arm64"));
        when(ssh.execute(eq(session), anyString(), any())).thenReturn(new SshCommandResult(0, "", ""));
        var stage = new EtcdRestoreTools(ssh, scripts).job(session, "arm64", 99L);
        verify(ssh).upload(session, Path.of("tools/yq_linux_arm64"), stage.directory() + "/yq");
        verify(ssh).upload(session, Path.of("tools/etcdutl-arm64"), stage.etcdutl());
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
