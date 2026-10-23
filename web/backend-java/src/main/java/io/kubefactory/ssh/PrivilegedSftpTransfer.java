package io.kubefactory.ssh;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.time.Duration;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;

/** SFTP remains a login-user channel; only guarded placement/readback runs as root. */
final class PrivilegedSftpTransfer {
    private static final Duration TIMEOUT = Duration.ofMinutes(10);
    private final SshService ssh;

    PrivilegedSftpTransfer(SshService ssh) { this.ssh = ssh; }

    void upload(SshSession session, Path local, String remote) throws IOException {
        if (!Files.isRegularFile(local, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(local)) {
            throw new IllegalArgumentException("本地上传文件必须是非符号链接普通文件");
        }
        ssh.preflightUploads(session, java.util.List.of(new SshService.Upload(local, remote, false)));
        if (!session.usesSudo()) {
            uploadAsRoot(session, local, remote);
            return;
        }
        try (Stage stage = stage(session)) {
            try (SftpClient sftp = SftpClientFactory.instance().createSftpClient(session.delegate())) {
                validateStage(sftp, stage);
                SshService.requireSafeRemoteFileTarget(sftp, stage.path + "/payload");
                sftp.put(local, stage.path + "/payload");
                preserveMode(sftp, local, stage.path + "/payload");
            }
            root(session, stage, "atomic_install \"${stage}/payload\" " + quote(remote));
        }
    }

    void uploadDirectory(SshSession session, Path local, String remote) throws IOException {
        ssh.preflightUploads(session, java.util.List.of(new SshService.Upload(local, remote, true)));
        if (!session.usesSudo()) {
            try (var paths = Files.walk(local)) {
                for (Path path : paths.toList()) {
                    String target = SshService.remotePathFor(local, path, remote);
                    if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                        RemoteFilePolicy.run(ssh, session, "创建目标目录", "checked_dir " + quote(target) + " 1\n");
                    } else {
                        SshService.rejectUnsafeLocalPath(local, path, false);
                        uploadAsRoot(session, path, target);
                    }
                }
            }
            return;
        }
        try (Stage stage = stage(session)) {
            try (SftpClient sftp = SftpClientFactory.instance().createSftpClient(session.delegate())) {
                validateStage(sftp, stage);
                Files.walkFileTree(local, new SimpleFileVisitor<>() {
                    @Override public FileVisitResult preVisitDirectory(Path path,
                            java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
                        SshService.rejectUnsafeLocalPath(local, path, true);
                        SshService.ensureRemoteDirectory(sftp, SshService.remotePathFor(local, path, stage.path + "/payload"));
                        return FileVisitResult.CONTINUE;
                    }
                    @Override public FileVisitResult visitFile(Path path,
                            java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
                        SshService.rejectUnsafeLocalPath(local, path, false);
                        String destination = SshService.remotePathFor(local, path, stage.path + "/payload");
                        SshService.requireSafeRemoteFileTarget(sftp, destination);
                        sftp.put(path, destination);
                        preserveMode(sftp, path, destination);
                        return FileVisitResult.CONTINUE;
                    }
                });
            }
            String command = "target=" + quote(remote) + "\n" + """
                    checked_dir "$target" 1
                    [ -d "${stage}/payload" ] && [ ! -L "${stage}/payload" ] || fail "$stage" '暂存目录异常'
                    invalid=$(find "${stage}/payload" -mindepth 1 ! -type d ! -type f -print -quit)
                    [ -z "$invalid" ] || fail "$invalid" '暂存内容包含特殊文件或符号链接'
                    find "${stage}/payload" -mindepth 1 -print0 | while IFS= read -r -d '' source; do
                        relative=${source#"${stage}/payload/"}
                        destination="${target}/${relative}"
                        if [ -d "$source" ]; then checked_dir "$destination" 1
                        else atomic_install "$source" "$destination"
                        fi
                    done
                    """;
            root(session, stage, command);
        }
    }

    void download(SshSession session, String remote, Path local) throws IOException {
        if (!session.usesSudo()) {
            RemoteFilePolicy.run(ssh, session, "下载源检查", "checked_dir "
                    + quote(remote.substring(0, remote.lastIndexOf('/')) + "/") + " 0\nchecked_file " + quote(remote) + "\n");
            Path parent = local.toAbsolutePath().normalize().getParent();
            if (parent != null) Files.createDirectories(parent);
            try (SftpClient sftp = SftpClientFactory.instance().createSftpClient(session.delegate())) {
                SshService.requireSafeRemoteFileTarget(sftp, remote);
                try (var input = sftp.read(remote)) {
                    Files.copy(input, local, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
            return;
        }
        try (Stage stage = stage(session)) {
            String command = "source=" + quote(remote) + "\n" + FileTransferPreflight.CAPACITY_SCRIPT + """
                    checked_dir "$(dirname -- "$source")" 0
                    [ -f "$source" ] && [ ! -L "$source" ] || fail "$source" '下载源不是普通文件'
                    [ ! -e "${stage}/payload" ] && [ ! -L "${stage}/payload" ] || fail "$stage" '下载暂存目标已存在'
                    checked_dir /tmp 0
                    reserve_space /tmp "$(stat -c '%s' -- "$source")" 1
                    verify_space
                    install -m 0600 -- "$source" "${stage}/payload"
                    chown --reference="$stage" -- "${stage}/payload"
                    """;
            root(session, stage, command);
            Path parent = local.toAbsolutePath().normalize().getParent();
            if (parent != null) Files.createDirectories(parent);
            if (Files.isSymbolicLink(local)) throw new IllegalArgumentException("本地下载目标不能是符号链接");
            try (SftpClient sftp = SftpClientFactory.instance().createSftpClient(session.delegate())) {
                validateStage(sftp, stage);
                SshService.requireSafeRemoteFileTarget(sftp, stage.path + "/payload");
                try (var input = sftp.read(stage.path + "/payload")) {
                    Files.copy(input, local, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    /** root 将数据直接上传至目标分区，避免额外占用 /tmp 存放大文件。 */
    private void uploadAsRoot(SshSession session, Path local, String remote) throws IOException {
        String parent = remote.substring(0, remote.lastIndexOf('/'));
        if (parent.isEmpty()) parent = "/";
        String allocate = "checked_file " + quote(remote) + "\nchecked_dir " + quote(parent)
                + " 1\nmktemp -- " + quote(parent + "/.kubefactory-upload.XXXXXXXXXX") + "\n";
        SshCommandResult allocation = ssh.execute(session, RemoteFilePolicy.script(session) + allocate, TIMEOUT);
        if (allocation.exitCode() != 0) throw RemoteFilePolicy.failure("创建上传临时文件", allocation);
        String temporary = allocation.stdout().trim();
        if (!temporary.matches(java.util.regex.Pattern.quote(parent + "/.kubefactory-upload.") + "[A-Za-z0-9]{10}")) {
            throw new IOException("目标上传临时文件路径异常");
        }
        try (RootUpload upload = new RootUpload(session, temporary)) {
            try (SftpClient sftp = SftpClientFactory.instance().createSftpClient(session.delegate())) {
                SshService.requireSafeRemoteFileTarget(sftp, temporary);
                sftp.put(local, temporary);
            }
            String commit = "target=" + quote(remote) + "\ntemporary=" + quote(temporary)
                    + "\nmode=" + Integer.toOctalString(localMode(local)) + "\n" + """
                    checked_file "$target"
                    checked_dir "$(dirname -- "$target")" 0
                    [ -f "$temporary" ] && [ ! -L "$temporary" ] || fail "$temporary" '上传临时文件异常'
                    if [ -e "$target" ]; then mode=$(stat -c '%a' -- "$target"); fi
                    chmod "$(printf '%o' "$((8#${mode} & 0755))")" -- "$temporary"
                    mv -fT -- "$temporary" "$target" || fail "$target" '原子替换失败'
                    """;
            RemoteFilePolicy.run(ssh, session, "提交上传文件", commit);
        }
    }

    private final class RootUpload implements AutoCloseable {
        private final SshSession session;
        private final String path;
        private RootUpload(SshSession session, String path) { this.session = session; this.path = path; }
        @Override public void close() throws IOException {
            RemoteFilePolicy.run(ssh, session, "上传临时文件清理", "checked_file " + quote(path)
                    + "\nrm -f -- " + quote(path) + "\n");
        }
    }

    private Stage stage(SshSession session) throws IOException {
        String command = "umask 077; [ -d /tmp ] && [ ! -L /tmp ] || exit 73; "
                + "stage=$(mktemp -d -- /tmp/kubefactory-transfer.XXXXXXXXXX) || exit 73; "
                + "chmod 0700 -- \"$stage\"; printf '%s\\n' \"$stage\"";
        SshCommandResult result = ssh.executeAsLogin(session, command, TIMEOUT);
        String path = result.stdout().trim();
        if (result.exitCode() != 0 || !path.matches("/tmp/kubefactory-transfer\\.[A-Za-z0-9]{10}")) {
            throw new IOException("无法创建登录用户的私有文件传输暂存目录");
        }
        return new Stage(session, path);
    }

    private static void preserveMode(SftpClient sftp, Path local, String remote) throws IOException {
        sftp.setStat(remote, new SftpClient.Attributes().perms(localMode(local)));
    }

    private static int localMode(Path local) throws IOException {
        int mode = 0644;
        if (Files.getFileStore(local).supportsFileAttributeView("posix")) {
            mode = 0;
            var permissions = Files.getPosixFilePermissions(local, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            for (var permission : permissions) {
                mode |= switch (permission) {
                    case OWNER_READ -> 0400;
                    case OWNER_WRITE -> 0200;
                    case OWNER_EXECUTE -> 0100;
                    case GROUP_READ -> 0040;
                    case GROUP_WRITE -> 0020;
                    case GROUP_EXECUTE -> 0010;
                    case OTHERS_READ -> 0004;
                    case OTHERS_WRITE -> 0002;
                    case OTHERS_EXECUTE -> 0001;
                };
            }
        }
        return mode & 0755;
    }

    private static void validateStage(SftpClient sftp, Stage stage) throws IOException {
        SftpClient.Attributes attrs = sftp.lstat(stage.path);
        if (!attrs.isDirectory() || attrs.isSymbolicLink()
                || Integer.toUnsignedLong(attrs.getUserId()) != Long.parseLong(stage.session.loginUid())
                || (attrs.getPermissions() & 0777) != 0700) {
            throw new IOException("文件传输暂存目录不是当前登录用户所有的 0700 普通目录");
        }
    }

    private void root(SshSession session, Stage stage, String command) throws IOException {
        String script = RemoteFilePolicy.script(session) + "stage=" + quote(stage.path) + "\n"
                + "[ -d \"$stage\" ] && [ ! -L \"$stage\" ] "
                + "&& [ \"$(stat -c '%u' -- \"$stage\")\" = " + quote(session.loginUid()) + " ] "
                + "&& [ \"$(stat -c '%a' -- \"$stage\")\" = 700 ] || fail \"$stage\" '私有暂存目录属主或权限异常'\n" + command;
        SshCommandResult result = ssh.execute(session, script, TIMEOUT);
        if (result.exitCode() != 0) throw RemoteFilePolicy.failure("特权文件传输", result);
    }

    private static String quote(String value) { return AuthorizedKeysService.shellQuote(value); }

    private final class Stage implements AutoCloseable {
        private final SshSession session;
        private final String path;
        private Stage(SshSession session, String path) { this.session = session; this.path = path; }
        @Override public void close() throws IOException {
            String command = "set -eu; stage=" + quote(path) + "; "
                    + "if [ ! -e \"$stage\" ] && [ ! -L \"$stage\" ]; then exit 0; fi; "
                    + "[ -d \"$stage\" ] && [ ! -L \"$stage\" ] "
                    + "&& [ \"$(stat -c '%u' -- \"$stage\")\" = " + quote(session.loginUid()) + " ] "
                    + "&& [ \"$(stat -c '%a' -- \"$stage\")\" = 700 ] || exit 73; "
                    + "rm -rf --one-file-system -- \"$stage\"";
            if (ssh.executeAsLogin(session, command, TIMEOUT).exitCode() != 0) {
                throw new IOException("登录用户私有文件传输暂存目录清理失败");
            }
        }
    }
}
