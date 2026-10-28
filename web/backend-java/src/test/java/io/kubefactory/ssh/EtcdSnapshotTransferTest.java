package io.kubefactory.ssh;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class EtcdSnapshotTransferTest {
    private static final String IMPORT = "98765432-1234-4567-89ab-123456789abc";
    private static final String TOOLS = "/var/lib/kubefactory/jobs/42/etcd-restore/tools";
    private static final String STAGE = "/tmp/kubefactory-etcd-import-42-" + IMPORT;
    @TempDir Path temporary;

    @Test
    void rejectsUnverifiedContextInvalidIdentityAndNonRegularSourceBeforeConnecting() throws Exception {
        SshService ssh = mock(SshService.class);
        EtcdSnapshotTransfer transfer = new EtcdSnapshotTransfer(ssh);
        SshSession session = new SshSession(mock(ClientSession.class));
        Path local = Files.writeString(temporary.resolve("snapshot.db"), "private");
        assertThatThrownBy(() -> transfer.upload(session, local, 42, IMPORT)).isInstanceOf(IllegalArgumentException.class);
        session.rootContext("0");
        assertThatThrownBy(() -> transfer.upload(session, local, 0, IMPORT)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> transfer.upload(session, local, 42, "../../other")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> transfer.upload(session, local, 42, IMPORT.toUpperCase())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> transfer.upload(session, temporary, 42, IMPORT)).isInstanceOf(IllegalArgumentException.class);
        session.rootContext("4294967296");
        assertThatThrownBy(() -> transfer.upload(session, local, 42, IMPORT)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(ssh);
    }

    @Test
    void rootAndSudoStreamIntoPrecreatedFileWithoutSftpCreateOrLocalPermissionInheritance() throws Exception {
        for (String uid : java.util.List.of("0", "1001")) {
            SshService ssh = mock(SshService.class);
            SshSession session = new SshSession(mock(ClientSession.class));
            session.rootContext(uid);
            when(ssh.execute(eq(session), anyString(), any())).thenReturn(new SshCommandResult(0, "", ""));
            when(ssh.executeAsLogin(eq(session), anyString(), any())).thenReturn(new SshCommandResult(0, "", ""));
            SftpClient sftp = mock(SftpClient.class);
            String destination = uid.equals("0") ? TOOLS + "/snapshot.upload" : STAGE + "/payload";
            var directoryAttributes = attributes(true, Integer.parseInt(uid));
            var fileAttributes = attributes(false, Integer.parseInt(uid));
            when(sftp.lstat(uid.equals("0") ? TOOLS : STAGE)).thenReturn(directoryAttributes);
            when(sftp.lstat(destination)).thenReturn(fileAttributes);
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            when(sftp.write(destination, SftpClient.OpenMode.Write, SftpClient.OpenMode.Truncate)).thenReturn(output);
            Path local = Files.writeString(temporary.resolve("snapshot-" + uid), "snapshot-private-data");
            SftpClientFactory factory = mock(SftpClientFactory.class);
            when(factory.createSftpClient(session.delegate())).thenReturn(sftp);
            try (var mocked = mockStatic(SftpClientFactory.class)) {
                mocked.when(SftpClientFactory::instance).thenReturn(factory);
                new EtcdSnapshotTransfer(ssh).upload(session, local, 42, IMPORT);
            }
            assertThat(output.toString(StandardCharsets.UTF_8)).isEqualTo("snapshot-private-data");
            verify(sftp).write(destination, SftpClient.OpenMode.Write, SftpClient.OpenMode.Truncate);
            verify(sftp, never()).put(any(Path.class), anyString());
            verify(sftp, never()).setStat(anyString(), any());
            ArgumentCaptor<String> commands = ArgumentCaptor.forClass(String.class);
            verify(ssh, times(3)).execute(eq(session), commands.capture(), any());
            assertThat(commands.getAllValues().get(0)).endsWith(EtcdSnapshotTransfer.PREPARE_ROOT);
            assertThat(commands.getAllValues().get(1)).endsWith(EtcdSnapshotTransfer.PLACE);
            assertThat(commands.getAllValues().get(2)).endsWith(EtcdSnapshotTransfer.CLEANUP);
            if (uid.equals("0")) verify(ssh, never()).executeAsLogin(any(), anyString(), any());
            else verify(ssh).executeAsLogin(eq(session), anyString(), any());
        }
    }

    @Test
    void interruptedTransferPreservesPrimaryErrorAndReportsFailedCleanup() throws Exception {
        SshService ssh = mock(SshService.class);
        SshSession session = new SshSession(mock(ClientSession.class));
        session.rootContext("0");
        when(ssh.execute(eq(session), anyString(), any()))
                .thenReturn(new SshCommandResult(0, "", ""))
                .thenThrow(new IOException("cleanup disconnected"));
        SftpClientFactory factory = mock(SftpClientFactory.class);
        IOException interrupted = new IOException("upload disconnected");
        when(factory.createSftpClient(session.delegate())).thenThrow(interrupted);
        Path local = Files.writeString(temporary.resolve("snapshot.db"), "private");
        try (var mocked = mockStatic(SftpClientFactory.class)) {
            mocked.when(SftpClientFactory::instance).thenReturn(factory);
            assertThatThrownBy(() -> new EtcdSnapshotTransfer(ssh).upload(session, local, 42, IMPORT))
                    .isSameAs(interrupted).satisfies(error -> {
                        assertThat(error.getSuppressed()).hasSize(1);
                        assertThat(error.getSuppressed()[0]).hasMessage("cleanup disconnected");
                    });
        }
        verify(ssh, times(2)).execute(eq(session), anyString(), any());
    }

    @Test
    void sftpRejectsReplacedSymlinkBeforeOpeningOutput() throws Exception {
        SshService ssh = mock(SshService.class);
        SshSession session = new SshSession(mock(ClientSession.class));
        session.rootContext("0");
        when(ssh.execute(eq(session), anyString(), any())).thenReturn(new SshCommandResult(0, "", ""));
        SftpClient sftp = mock(SftpClient.class);
        var directoryAttributes = attributes(true, 0);
        when(sftp.lstat(TOOLS)).thenReturn(directoryAttributes);
        SftpClient.Attributes link = attributes(false, 0);
        when(link.isSymbolicLink()).thenReturn(true);
        when(sftp.lstat(TOOLS + "/snapshot.upload")).thenReturn(link);
        SftpClientFactory factory = mock(SftpClientFactory.class);
        when(factory.createSftpClient(session.delegate())).thenReturn(sftp);
        Path local = Files.writeString(temporary.resolve("snapshot.db"), "private");
        try (var mocked = mockStatic(SftpClientFactory.class)) {
            mocked.when(SftpClientFactory::instance).thenReturn(factory);
            assertThatThrownBy(() -> new EtcdSnapshotTransfer(ssh).upload(session, local, 42, IMPORT))
                    .isInstanceOf(IOException.class).hasMessageContaining("权限异常");
        }
        verify(sftp, never()).write(anyString(), any(SftpClient.OpenMode[].class));
    }

    @Test
    void isolatedBashRootTransferKeepsPrivatePermissionsAndRecognizableInterruptedResidue() throws Exception {
        Path root = fixture();
        String script = script(root, "0");
        Path tools = root.resolve(TOOLS.substring(1));
        Path upload = tools.resolve("snapshot.upload");
        assertThat(bash(script + EtcdSnapshotTransfer.PREPARE_ROOT).code()).isZero();
        assertPrivate(upload, 0, "rw-------");
        Files.writeString(upload, "partial-sensitive-snapshot");
        Result retry = bash(script + EtcdSnapshotTransfer.PREPARE_ROOT);
        assertThat(retry.code()).isEqualTo(73);
        assertThat(upload).hasContent("partial-sensitive-snapshot");
        assertThat(bash(script + EtcdSnapshotTransfer.CLEANUP).code()).isZero();
        assertThat(upload).doesNotExist();
        assertThat(bash(script + EtcdSnapshotTransfer.PREPARE_ROOT).code()).isZero();
        Files.writeString(upload, "complete-sensitive-snapshot");
        assertThat(bash(script + EtcdSnapshotTransfer.PLACE + EtcdSnapshotTransfer.CLEANUP).code()).isZero();
        assertThat(tools.resolve("snapshot.db")).hasContent("complete-sensitive-snapshot");
        assertPrivate(tools.resolve("snapshot.db"), 0, "rw-------");
        try (var paths = Files.list(tools)) { assertThat(paths.map(path -> path.getFileName().toString())).containsExactly("snapshot.db"); }
    }

    @Test
    void isolatedBashSudoTransferUsesNumericLoginUidAndCanRecoverAfterDisconnect() throws Exception {
        Path root = fixture();
        assumeTrue(bash("command -v setpriv").code() == 0, "需要 util-linux setpriv 运行隔离数字UID");
        String script = script(root, "1001");
        Path stage = root.resolve(STAGE.substring(1));
        Path payload = stage.resolve("payload");
        assertThat(bash(script + EtcdSnapshotTransfer.PREPARE_ROOT).code()).isZero();
        assertThat(asLogin(script + EtcdSnapshotTransfer.PREPARE_LOGIN).code()).isZero();
        assertPrivate(stage, 1001, "rwx------");
        assertPrivate(payload, 1001, "rw-------");
        assertThat(asLogin(script + "printf partial-snapshot > \"$payload\"\n").code()).isZero();
        assertThat(bash(script + EtcdSnapshotTransfer.PREPARE_ROOT).code()).isEqualTo(73);
        assertThat(payload).hasContent("partial-snapshot");
        Path sibling = Files.createDirectory(root.resolve("tmp/kubefactory-etcd-import-43-" + IMPORT));
        Files.writeString(sibling.resolve("payload"), "other-job");
        assertThat(bash(script + EtcdSnapshotTransfer.CLEANUP).code()).isZero();
        assertThat(stage).doesNotExist();
        assertThat(sibling.resolve("payload")).hasContent("other-job");
        assertThat(bash(script + EtcdSnapshotTransfer.PREPARE_ROOT).code()).isZero();
        assertThat(asLogin(script + EtcdSnapshotTransfer.PREPARE_LOGIN + "printf complete-snapshot > \"$payload\"\n").code()).isZero();
        assertThat(bash(script + EtcdSnapshotTransfer.PLACE + EtcdSnapshotTransfer.CLEANUP).code()).isZero();
        Path target = root.resolve(TOOLS.substring(1)).resolve("snapshot.db");
        assertThat(target).hasContent("complete-snapshot");
        assertPrivate(target, 0, "rw-------");
        assertThat(stage).doesNotExist();
    }

    @Test
    void isolatedBashAcceptsWritableParentsButRejectsUnsafeTargetsStagesAndHardlinks() throws Exception {
        Path root = fixture();
        String script = script(root, "1001");
        Path tools = root.resolve(TOOLS.substring(1));
        assertThat(bash(script + EtcdSnapshotTransfer.PREPARE_ROOT + EtcdSnapshotTransfer.CLEANUP).code()).isZero();
        Path sentinel = Files.writeString(root.resolve("sentinel"), "untouched");
        Path target = Files.createSymbolicLink(tools.resolve("snapshot.db"), sentinel);
        assertThat(bash(script + EtcdSnapshotTransfer.PREPARE_ROOT).code()).isEqualTo(73);
        assertThat(sentinel).hasContent("untouched");
        Files.delete(target);
        Path stage = Files.createSymbolicLink(root.resolve(STAGE.substring(1)), sentinel);
        assertThat(bash(script + EtcdSnapshotTransfer.PREPARE_ROOT).code()).isEqualTo(73);
        assertThat(tools.resolve("snapshot.upload")).doesNotExist();
        Files.delete(stage);
        Files.setAttribute(tools.getParent(), "unix:uid", 1002);
        Files.setPosixFilePermissions(tools.getParent(), PosixFilePermissions.fromString("rwxrwxrwx"));
        assertThat(bash(script + EtcdSnapshotTransfer.PREPARE_ROOT).code()).isZero();
        Path upload = tools.resolve("snapshot.upload");
        Files.writeString(upload, "private");
        Files.createLink(tools.resolve("extra-link"), upload);
        assertThat(bash(script + EtcdSnapshotTransfer.PLACE).code()).isEqualTo(73);
        assertThat(bash(script + EtcdSnapshotTransfer.CLEANUP).code()).isEqualTo(73);
        assertThat(upload).hasContent("private");
    }

    @Test
    void isolatedBashAcceptsSymlinkedAncestorsButStillRequiresPrivateToolsDirectory() throws Exception {
        Path root = fixture();
        String script = script(root, "0");
        Path tools = root.resolve(TOOLS.substring(1));
        assertThat(bash(script + EtcdSnapshotTransfer.PREPARE_ROOT + EtcdSnapshotTransfer.CLEANUP).code()).isZero();
        Path parent = tools.getParent();
        Path actual = parent.resolveSibling("etcd-restore-actual");
        Files.move(parent, actual);
        Files.createSymbolicLink(parent, actual);
        assertThat(bash(script + EtcdSnapshotTransfer.PREPARE_ROOT + EtcdSnapshotTransfer.CLEANUP).code()).isZero();
        Files.setPosixFilePermissions(tools, PosixFilePermissions.fromString("rwxr-x---"));
        assertThat(bash(script + EtcdSnapshotTransfer.PREPARE_ROOT).code()).isEqualTo(73);
        assertThat(tools.resolve("snapshot.upload")).doesNotExist();
    }

    private Path fixture() throws Exception {
        assumeTrue(System.getProperty("os.name").equals("Linux"), "隔离 Bash 测试需要 Linux 文件权限语义");
        assumeTrue(((Number) Files.getAttribute(temporary, "unix:uid")).intValue() == 0, "需要隔离测试环境的数字UID切换权限");
        // 只操作本测试临时目录；不修改系统账号、实际 /var 或 /tmp 下的导入任务。
        Files.setPosixFilePermissions(temporary, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path root = Files.createDirectory(temporary.resolve("system"));
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path tmp = Files.createDirectory(root.resolve("tmp"));
        Files.setAttribute(tmp, "unix:mode", 01777);
        // JUnit 的 /tmp 父目录允许遍历；fixture 下的目录和文件保持真实 UID/权限语义。
        return root;
    }

    private String script(Path root, String uid) { return EtcdSnapshotTransfer.script(42, IMPORT, uid, root.toString()); }

    private Result asLogin(String script) throws Exception {
        return bash("exec setpriv --reuid 1001 --regid 1001 --clear-groups /bin/bash -c " + RemoteFilePolicy.quote(script));
    }

    private Result bash(String script) throws Exception {
        Process process = new ProcessBuilder("/bin/bash", "-c", script).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Result(process.waitFor(), output);
    }

    private void assertPrivate(Path path, int uid, String permissions) throws Exception {
        assertThat(Files.getAttribute(path, "unix:uid")).isEqualTo(uid);
        assertThat(Files.getPosixFilePermissions(path)).isEqualTo(PosixFilePermissions.fromString(permissions));
    }

    private static SftpClient.Attributes attributes(boolean directory, int uid) {
        SftpClient.Attributes attributes = mock(SftpClient.Attributes.class);
        when(attributes.isDirectory()).thenReturn(directory);
        when(attributes.isRegularFile()).thenReturn(!directory);
        when(attributes.getUserId()).thenReturn(uid);
        when(attributes.getPermissions()).thenReturn(directory ? 0700 : 0600);
        return attributes;
    }

    private record Result(int code, String output) { }
}
