package io.kubefactory.ssh;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.apache.sshd.client.channel.ChannelExec;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;
import org.springframework.stereotype.Service;

@Service
public final class SshService {

    private static final int MAX_CAPTURE_BYTES = 1024 * 1024;
    private static final Duration PRIVILEGE_TIMEOUT = Duration.ofSeconds(30);

    /** Verify the actual login UID and an executable root Bash, never the account name. */
    public void requireRootAccess(SshSession session) throws IOException {
        if (session == null) throw new IllegalArgumentException("SSH 会话不能为空");
        session.clearRootContext();
        SshCommandResult identity = executeAsLogin(session, "/usr/bin/id -u", PRIVILEGE_TIMEOUT);
        String uid = identity.stdout().trim();
        if (identity.exitCode() != 0 || !uid.matches("[0-9]{1,10}")) {
            throw new IOException("无法验证远程登录用户的实际 UID");
        }
        String probe = "test \"$(/usr/bin/id -u)\" = 0 && printf '__KF_ROOT_BASH__=0\\n'";
        String command = ("0".equals(uid) ? "" : "sudo -n -k -H -u root -- ")
                + "/bin/bash -p -c " + AuthorizedKeysService.shellQuote(probe);
        SshCommandResult result = executeAsLogin(session, command, PRIVILEGE_TIMEOUT);
        if (result.exitCode() != 0 || !"__KF_ROOT_BASH__=0".equals(result.stdout().trim())) {
            if ("0".equals(uid)) throw new SshPrivilegeException("远程权限校验失败：实际 UID=0，但 root Bash 身份验证未通过");
            throw new SshPrivilegeException("远程权限校验失败：需要可非交互执行 root Bash 的免密 sudo 权限；"
                    + "本版本不接受 sudo 口令或需要终端交互的授权");
        }
        session.rootContext(uid);
    }

    public SshCommandResult executeAsLogin(SshSession session, String command, Duration timeout) throws IOException {
        return execute(session, command, timeout, null, false);
    }

    public SshCommandResult execute(SshSession session, String command, Duration timeout) throws IOException {
        return execute(session, command, timeout, null);
    }

    /** UTF-8 fragments are decoded independently for stdout/stderr before delivery. */
    public SshCommandResult executeStreaming(
            SshSession session, String command, Duration timeout, OutputListener listener) throws IOException {
        if (listener == null) throw new IllegalArgumentException("输出监听器不能为空");
        return execute(session, command, timeout, listener);
    }

    private SshCommandResult execute(
            SshSession session, String command, Duration timeout, OutputListener listener) throws IOException {
        return execute(session, command, timeout, listener, true);
    }

    private SshCommandResult execute(SshSession session, String command, Duration timeout,
            OutputListener listener, boolean rootContext) throws IOException {
        if (session == null) throw new IllegalArgumentException("SSH 会话不能为空");
        if (command == null || command.isBlank()) throw new IllegalArgumentException("远程命令不能为空");
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("命令超时必须大于 0");
        }

        StreamingOutputStream stdout = new StreamingOutputStream("stdout", listener);
        StreamingOutputStream stderr = new StreamingOutputStream("stderr", listener);
        try (ChannelExec channel = session.delegate().createExecChannel(rootContext ? session.command(command) : command)) {
            channel.setOut(stdout);
            channel.setErr(stderr);
            channel.open().verify(timeout);
            Set<ClientChannelEvent> events = channel.waitFor(
                    EnumSet.of(ClientChannelEvent.CLOSED), timeout);
            stdout.checkFailure();
            stderr.checkFailure();
            if (events.contains(ClientChannelEvent.TIMEOUT) || channel.getExitStatus() == null) {
                throw new SshCommandTimeoutException("远程命令执行超时");
            }
            return new SshCommandResult(
                    channel.getExitStatus(), stdout.asString(), stderr.asString());
        } finally {
            // Channel close precedes the final decode, including the timeout/disconnect path.
            try { stdout.finish(); } finally { stderr.finish(); }
        }
    }

    @FunctionalInterface
    public interface OutputListener {
        void accept(String stream, String text) throws IOException;
    }

    public record Upload(Path local, String remote, boolean directory) { }

    public void preflightUploads(SshSession session, List<Upload> uploads) throws IOException {
        FileTransferPreflight.check(this, session, uploads);
    }

    public void ensureDirectories(SshSession session, List<String> directories) throws IOException {
        if (!session.hasRootContext()) {
            // 兼容未启用安装提权上下文的基础 SFTP 调用方。
            String command = "umask 077 && mkdir -p " + directories.stream()
                    .map(SshService::normalizeRemoteDirectory).map(RemoteFilePolicy::quote)
                    .collect(java.util.stream.Collectors.joining(" "));
            SshCommandResult result = execute(session, "bash -lc " + RemoteFilePolicy.quote(command), PRIVILEGE_TIMEOUT);
            if (result.exitCode() != 0) throw RemoteFilePolicy.failure("创建远端目录", result);
            return;
        }
        StringBuilder checks = new StringBuilder();
        StringBuilder create = new StringBuilder();
        for (String directory : directories.stream().distinct().toList()) {
            String path = RemoteFilePolicy.quote(normalizeRemoteDirectory(directory));
            checks.append("checked_dir ").append(path).append(" 2\n");
            create.append("checked_dir ").append(path).append(" 1\n");
        }
        RemoteFilePolicy.run(this, session, "创建远端目录", checks.toString() + create);
    }

    public void upload(SshSession session, Path local, String remotePath) throws IOException {
        if (session == null) throw new IllegalArgumentException("SSH 会话不能为空");
        if (local == null || !Files.isRegularFile(local, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(local)) {
            throw new IllegalArgumentException("本地上传文件不存在");
        }
        if (remotePath == null || remotePath.isBlank()) {
            throw new IllegalArgumentException("远端路径不能为空");
        }
        if (session.hasRootContext()) {
            new PrivilegedSftpTransfer(this).upload(session, local, normalizeRemoteFile(remotePath));
            return;
        }
        try (SftpClient sftp = SftpClientFactory.instance().createSftpClient(session.delegate())) {
            String normalizedRemote = normalizeRemoteFile(remotePath);
            int separator = normalizedRemote.lastIndexOf('/');
            if (separator > 0) ensureRemoteDirectory(sftp, normalizedRemote.substring(0, separator));
            requireSafeRemoteFileTarget(sftp, normalizedRemote);
            sftp.put(local, normalizedRemote);
        }
    }

    /** ETCD 敏感快照使用可按任务回收的固定私有暂存路径。 */
    public void uploadEtcdSnapshot(SshSession session, Path local, long jobId, String importId) throws IOException {
        new EtcdSnapshotTransfer(this).upload(session, local, jobId, importId);
    }

    public void uploadDirectory(SshSession session, Path localDirectory, String remoteDirectory)
            throws IOException {
        if (session == null) throw new IllegalArgumentException("SSH 会话不能为空");
        if (localDirectory == null || !Files.isDirectory(localDirectory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("本地上传目录不存在");
        }
        if (Files.isSymbolicLink(localDirectory)) {
            throw new IllegalArgumentException("本地上传目录不能是符号链接");
        }
        String normalizedRemote = normalizeRemoteDirectory(remoteDirectory);
        Path root = localDirectory.toAbsolutePath().normalize();
        if (session.hasRootContext()) {
            new PrivilegedSftpTransfer(this).uploadDirectory(session, root, normalizedRemote);
            return;
        }
        try (SftpClient sftp = SftpClientFactory.instance().createSftpClient(session.delegate())) {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(
                        Path directory, java.nio.file.attribute.BasicFileAttributes attrs)
                        throws IOException {
                    rejectUnsafeLocalPath(root, directory, true);
                    ensureRemoteDirectory(sftp, remotePathFor(root, directory, normalizedRemote));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(
                        Path file, java.nio.file.attribute.BasicFileAttributes attrs)
                        throws IOException {
                    rejectUnsafeLocalPath(root, file, false);
                    String remotePath = remotePathFor(root, file, normalizedRemote);
                    int separator = remotePath.lastIndexOf('/');
                    if (separator > 0) ensureRemoteDirectory(sftp, remotePath.substring(0, separator));
                    requireSafeRemoteFileTarget(sftp, remotePath);
                    sftp.put(file, remotePath);
                    return FileVisitResult.CONTINUE;
                }
            });
        }
    }

    public void download(SshSession session, String remotePath, Path local) throws IOException {
        if (session == null) throw new IllegalArgumentException("SSH 会话不能为空");
        if (remotePath == null || remotePath.isBlank()) {
            throw new IllegalArgumentException("远端路径不能为空");
        }
        if (local == null) throw new IllegalArgumentException("本地下载路径不能为空");
        if (Files.isSymbolicLink(local)) throw new IllegalArgumentException("本地下载目标不能是符号链接");
        if (session.hasRootContext()) {
            new PrivilegedSftpTransfer(this).download(session, normalizeRemoteFile(remotePath), local);
            return;
        }
        Path parent = local.toAbsolutePath().normalize().getParent();
        if (parent != null) Files.createDirectories(parent);
        try (SftpClient sftp = SftpClientFactory.instance().createSftpClient(session.delegate())) {
            String normalized = normalizeRemoteFile(remotePath);
            int separator = normalized.lastIndexOf('/');
            String current = "";
            for (String part : normalized.substring(0, separator).split("/")) {
                if (part.isEmpty()) continue;
                current += "/" + part;
                requireSafeRemoteDirectory(current, sftp.lstat(current));
            }
            SftpClient.Attributes attrs = sftp.lstat(normalized);
            if (attrs.isSymbolicLink() || !attrs.isRegularFile()) {
                throw new IllegalArgumentException("远端下载源必须是非符号链接普通文件");
            }
            try (java.io.InputStream input = sftp.read(normalized)) {
                Files.copy(input, local, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    static void rejectUnsafeLocalPath(Path root, Path path, boolean directory) {
        Path normalized = path.toAbsolutePath().normalize();
        if (normalized.toString().indexOf('\n') >= 0 || normalized.toString().indexOf('\r') >= 0) {
            throw new IllegalArgumentException("本地上传路径包含控制字符");
        }
        if (!normalized.startsWith(root)) {
            throw new IllegalArgumentException("本地上传路径越界");
        }
        if (Files.isSymbolicLink(path)) {
            throw new IllegalArgumentException("本地上传目录包含符号链接");
        }
        if (!directory && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("本地上传目录只能包含普通文件");
        }
    }

    static String normalizeRemoteDirectory(String remoteDirectory) {
        if (remoteDirectory == null || remoteDirectory.isBlank()) {
            throw new IllegalArgumentException("远端目录不能为空");
        }
        String value = remoteDirectory.replace('\\', '/');
        if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0 || value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("远端目录包含控制字符");
        }
        if (!value.startsWith("/")) {
            throw new IllegalArgumentException("远端目录必须是绝对路径");
        }
        List<String> segments = java.util.Arrays.stream(value.split("/"))
                .filter(segment -> !segment.isBlank())
                .toList();
        if (segments.stream().anyMatch(segment -> ".".equals(segment) || "..".equals(segment))) {
            throw new IllegalArgumentException("远端目录越界");
        }
        return "/" + String.join("/", segments);
    }

    private static String normalizeRemoteFile(String remotePath) {
        if (remotePath.endsWith("/") || remotePath.endsWith("\\")) {
            throw new IllegalArgumentException("远端文件路径不能为空");
        }
        String normalized = normalizeRemoteDirectory(remotePath);
        return normalized;
    }

    static String remotePathFor(Path root, Path path, String remoteRoot) {
        Path relative = root.relativize(path.toAbsolutePath().normalize());
        if (relative.getNameCount() == 0) return remoteRoot;
        String suffix = relative.toString().replace('\\', '/');
        if (suffix.contains("../") || suffix.equals("..")) {
            throw new IllegalArgumentException("本地上传路径越界");
        }
        return remoteRoot.endsWith("/") ? remoteRoot + suffix : remoteRoot + "/" + suffix;
    }

    static void ensureRemoteDirectory(SftpClient sftp, String remoteDirectory) throws IOException {
        String normalized = normalizeRemoteDirectory(remoteDirectory);
        String current = "";
        for (String segment : normalized.substring(1).split("/")) {
            current += "/" + segment;
            SftpClient.Attributes attributes;
            try {
                attributes = sftp.lstat(current);
            } catch (SftpException exception) {
                if (exception.getStatus() != SftpConstants.SSH_FX_NO_SUCH_FILE
                        && exception.getStatus() != SftpConstants.SSH_FX_NO_SUCH_PATH) {
                    throw exception;
                }
                try {
                    sftp.mkdir(current);
                } catch (SftpException mkdirException) {
                    if (mkdirException.getStatus() != SftpConstants.SSH_FX_FILE_ALREADY_EXISTS) {
                        throw mkdirException;
                    }
                }
                attributes = sftp.lstat(current);
            }
            requireSafeRemoteDirectory(current, attributes);
        }
    }

    private static void requireSafeRemoteDirectory(
            String remotePath, SftpClient.Attributes attributes) {
        if (attributes.isSymbolicLink() || !attributes.isDirectory()) {
            throw new IllegalArgumentException("远端目录不是安全的普通目录: " + remotePath);
        }
    }

    static void requireSafeRemoteFileTarget(SftpClient sftp, String remotePath)
            throws IOException {
        SftpClient.Attributes attributes;
        try {
            attributes = sftp.lstat(remotePath);
        } catch (SftpException exception) {
            if (exception.getStatus() == SftpConstants.SSH_FX_NO_SUCH_FILE
                    || exception.getStatus() == SftpConstants.SSH_FX_NO_SUCH_PATH) {
                return;
            }
            throw exception;
        }
        if (attributes.isSymbolicLink() || !attributes.isRegularFile()) {
            throw new IllegalArgumentException("远端文件不是可安全覆盖的普通文件: " + remotePath);
        }
    }

    private static final class StreamingOutputStream extends OutputStream {
        private final String stream;
        private final OutputListener listener;
        private final ByteArrayOutputStream capture = new ByteArrayOutputStream();
        private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE);
        private byte[] remainder = new byte[0];
        private boolean finished;
        private IOException failure;

        private StreamingOutputStream(String stream, OutputListener listener) {
            this.stream = stream;
            this.listener = listener;
        }

        @Override public synchronized void write(int value) throws IOException {
            write(new byte[] {(byte) value}, 0, 1);
        }

        @Override public synchronized void write(byte[] bytes, int offset, int length) throws IOException {
            if (finished) return;
            if (listener == null && capture.size() + length > MAX_CAPTURE_BYTES) {
                failure = new IOException("远程命令输出超过 1 MiB 限制");
                throw failure;
            }
            capture.write(bytes, offset, Math.min(length, MAX_CAPTURE_BYTES - capture.size()));
            if (listener != null) {
                ByteBuffer input = ByteBuffer.allocate(remainder.length + length);
                input.put(remainder).put(bytes, offset, length).flip();
                decode(input, false);
                remainder = new byte[input.remaining()];
                input.get(remainder);
            }
        }

        private void decode(ByteBuffer input, boolean end) throws IOException {
            CharBuffer output = CharBuffer.allocate(4096);
            while (true) {
                var result = decoder.decode(input, output, end);
                output.flip();
                if (output.hasRemaining()) {
                    try { listener.accept(stream, output.toString()); }
                    catch (IOException exception) { failure = exception; throw exception; }
                }
                output.clear();
                if (!result.isOverflow()) break;
            }
        }

        private synchronized void finish() throws IOException {
            if (finished) return;
            finished = true;
            if (listener != null) decode(ByteBuffer.wrap(remainder), true);
            remainder = new byte[0];
        }

        @Override public void close() throws IOException { finish(); }

        private synchronized String asString() {
            return capture.toString(StandardCharsets.UTF_8);
        }

        private synchronized void checkFailure() throws IOException {
            if (failure != null) throw failure;
        }
    }
}
