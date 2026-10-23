package io.kubefactory.ssh;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class PrivilegedSftpTransferTest {
    @TempDir Path directory;
    private static final String STAGE = "/tmp/kubefactory-transfer.0123456789";

    @Test
    void rootUploadsToTargetPartitionAndCleansTemporaryFileOnSftpFailure() throws Exception {
        SshService ssh = mock(SshService.class);
        SshSession session = new SshSession(mock(ClientSession.class));
        session.rootContext("0");
        String temporary = "/opt/kubefactory/.kubefactory-upload.0123456789";
        when(ssh.execute(eq(session), anyString(), any()))
                .thenReturn(new SshCommandResult(0, temporary + "\n", ""), new SshCommandResult(0, "", ""));
        SftpClient sftp = mock(SftpClient.class);
        SftpClient.Attributes file = mock(SftpClient.Attributes.class);
        when(file.isRegularFile()).thenReturn(true);
        when(sftp.lstat(temporary)).thenReturn(file);
        Path local = Files.writeString(directory.resolve("source.env"), "private");
        IOException failure = new IOException("sftp write failed");
        doThrow(failure).when(sftp).put(local, temporary);
        SftpClientFactory factory = mock(SftpClientFactory.class);
        when(factory.createSftpClient(session.delegate())).thenReturn(sftp);
        try (var ignored = mockStatic(SftpClientFactory.class)) {
            ignored.when(SftpClientFactory::instance).thenReturn(factory);
            assertThatThrownBy(() -> new PrivilegedSftpTransfer(ssh).upload(
                    session, local, "/opt/kubefactory/source.env")).isSameAs(failure);
        }
        verify(ssh, never()).executeAsLogin(any(), anyString(), any());
        verify(sftp, never()).setStat(anyString(), any());
        ArgumentCaptor<String> scripts = ArgumentCaptor.forClass(String.class);
        verify(ssh, times(2)).execute(eq(session), scripts.capture(), any());
        assertThat(scripts.getAllValues().get(0)).endsWith(
                "mktemp -- '/opt/kubefactory/.kubefactory-upload.XXXXXXXXXX'\n");
        assertThat(scripts.getAllValues().get(1)).endsWith("rm -f -- '" + temporary + "'\n");
    }

    @Test
    void fileErrorsKeepSpecificPathWithoutLeakingOtherRemoteOutput() {
        IOException error = RemoteFilePolicy.failure("上传前路径检查", new SshCommandResult(73, "secret-out",
                "secret-err\nKF_FILE_ERROR: /home/app: 属主 UID=1002\n"));
        assertThat(error).hasMessageContaining("/home/app").hasMessageContaining("UID=1002")
                .hasMessageNotContaining("secret-out").hasMessageNotContaining("secret-err");
    }

    @Test
    void stagesAsLoginMovesAsRootAndCleansAsLogin() throws Exception {
        SshService ssh = mock(SshService.class);
        SshSession session = new SshSession(mock(ClientSession.class));
        session.rootContext("1001");
        SftpClient sftp = mock(SftpClient.class);
        SftpClient.Attributes stage = mock(SftpClient.Attributes.class);
        when(stage.isDirectory()).thenReturn(true);
        when(stage.getUserId()).thenReturn(1001);
        when(stage.getPermissions()).thenReturn(0700);
        when(sftp.lstat(STAGE)).thenReturn(stage);
        when(sftp.lstat(STAGE + "/payload"))
                .thenThrow(new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "missing"));
        when(ssh.executeAsLogin(eq(session), anyString(), any()))
                .thenReturn(new SshCommandResult(0, STAGE + "\n", ""), new SshCommandResult(0, "", ""));
        when(ssh.execute(eq(session), anyString(), any())).thenReturn(new SshCommandResult(0, "", ""));
        Path local = Files.writeString(directory.resolve("source.sh"), "#!/bin/bash\nexit 0\n");
        SftpClientFactory factory = mock(SftpClientFactory.class);
        when(factory.createSftpClient(session.delegate())).thenReturn(sftp);
        try (var ignored = mockStatic(SftpClientFactory.class)) {
            ignored.when(SftpClientFactory::instance).thenReturn(factory);
            new PrivilegedSftpTransfer(ssh).upload(session, local, "/opt/kubefactory/source.sh");
        }
        var order = inOrder(ssh, sftp);
        order.verify(ssh).executeAsLogin(eq(session), anyString(), any());
        order.verify(sftp).put(local, STAGE + "/payload");
        order.verify(sftp).setStat(eq(STAGE + "/payload"), any(SftpClient.Attributes.class));
        order.verify(ssh).execute(eq(session), anyString(), any());
        order.verify(ssh).executeAsLogin(eq(session), anyString(), any());
        ArgumentCaptor<String> script = ArgumentCaptor.forClass(String.class);
        verify(ssh).execute(eq(session), script.capture(), any());
        assertThat(script.getValue()).contains("mv -fT", "[ ! -L", "stat -c '%u'", "& 0755");
    }

    @Test
    void cleanupFailureIsSuppressedWhenMainTransferFails() throws Exception {
        SshService ssh = mock(SshService.class);
        SshSession session = new SshSession(mock(ClientSession.class));
        session.rootContext("1001");
        when(ssh.executeAsLogin(eq(session), anyString(), any()))
                .thenReturn(new SshCommandResult(0, STAGE + "\n", ""), new SshCommandResult(1, "", ""));
        IOException transferFailure = new IOException("primary transfer failure");
        when(ssh.execute(eq(session), anyString(), any())).thenThrow(transferFailure);
        assertThatThrownBy(() -> new PrivilegedSftpTransfer(ssh).download(
                session, "/root/artifact", directory.resolve("nested/download")))
                .isSameAs(transferFailure)
                .satisfies(error -> {
                    assertThat(error.getSuppressed()).hasSize(1);
                    assertThat(error.getSuppressed()[0]).isInstanceOf(IOException.class).hasMessageContaining("清理失败");
                });
        assertThat(directory.resolve("nested/download")).doesNotExist();
        verify(ssh, times(2)).executeAsLogin(eq(session), anyString(), any());
    }
}
