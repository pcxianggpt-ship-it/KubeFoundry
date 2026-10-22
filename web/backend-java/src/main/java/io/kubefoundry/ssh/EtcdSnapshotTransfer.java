package io.kubefoundry.ssh;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;

/** 仅用于 ETCD 快照；固定路径使断连后的敏感副本可由导入清理协议回收。 */
final class EtcdSnapshotTransfer {
    private static final Duration TIMEOUT = Duration.ofMinutes(10);
    private static final String UUID_PATTERN = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private final SshService ssh;

    EtcdSnapshotTransfer(SshService ssh) { this.ssh = ssh; }

    void upload(SshSession session, Path local, long jobId, String importId) throws IOException {
        if (session == null || !session.hasRootContext()) {
            throw new IllegalArgumentException("ETCD 快照上传需要已验证的 root 上下文");
        }
        String script = script(jobId, importId, session.loginUid(), "");
        if (local == null || Files.isSymbolicLink(local) || !Files.isRegularFile(local, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("本地 ETCD 快照必须是非符号链接普通文件");
        }
        String tools = "/var/lib/kubefoundry/jobs/" + jobId + "/etcd-restore/tools";
        String stage = "/tmp/kubefoundry-etcd-import-" + jobId + "-" + importId;
        ssh.preflightUploads(session, java.util.List.of(new SshService.Upload(local, tools + "/snapshot.db", false)));
        run(session, script + PREPARE_ROOT, false, "准备 ETCD 快照私有目标");
        // prepare 成功后只清理本次创建的路径；prepare 断连留下的路径由持久化 cleanup_pending 回收。
        try (TransferCleanup ignored = new TransferCleanup(session, script)) {
            if (session.usesSudo()) run(session, script + PREPARE_LOGIN, true, "准备 ETCD 快照登录暂存");
            String destination = session.usesSudo() ? stage + "/payload" : tools + "/snapshot.upload";
            try (SftpClient sftp = SftpClientFactory.instance().createSftpClient(session.delegate())) {
                if (session.usesSudo()) requireAttributes(sftp.lstat(stage), true, session.loginUid());
                else requireAttributes(sftp.lstat(tools), true, "0");
                requireAttributes(sftp.lstat(destination), false, session.loginUid());
                // 文件已以 0600 创建；禁止 SFTP Create，避免上传中断时出现默认宽权限的文件。
                try (var input = Files.newInputStream(local, LinkOption.NOFOLLOW_LINKS);
                        var output = sftp.write(destination, SftpClient.OpenMode.Write, SftpClient.OpenMode.Truncate)) {
                    input.transferTo(output);
                }
            }
            run(session, script + PLACE, false, "放置 ETCD 快照");
        }
    }

    private static void requireAttributes(SftpClient.Attributes attributes, boolean directory, String uid)
            throws IOException {
        if (attributes.isSymbolicLink() || (directory ? !attributes.isDirectory() : !attributes.isRegularFile())
                || Integer.toUnsignedLong(attributes.getUserId()) != Long.parseLong(uid)
                || (attributes.getPermissions() & 07777) != (directory ? 0700 : 0600)) {
            throw new IOException("ETCD 快照暂存的类型、属主或私有权限异常");
        }
    }

    private void run(SshSession session, String command, boolean login, String operation) throws IOException {
        SshCommandResult result = login ? ssh.executeAsLogin(session, command, TIMEOUT) : ssh.execute(session, command, TIMEOUT);
        if (result.exitCode() != 0) throw RemoteFilePolicy.failure(operation, result);
    }

    private final class TransferCleanup implements AutoCloseable {
        private final SshSession session;
        private final String script;
        private TransferCleanup(SshSession session, String script) { this.session = session; this.script = script; }
        @Override public void close() throws IOException {
            // 清理失败必须向上抛出，不能据此宣告 cleanup_pending 已完成。
            run(session, script + CLEANUP, false, "清理 ETCD 快照上传暂存");
        }
    }

    /** systemRoot 只由隔离测试显式传入；生产调用固定为空，不读取远端环境覆盖路径。 */
    static String script(long jobId, String importId, String loginUid, String systemRoot) {
        if (jobId <= 0 || importId == null || !importId.matches(UUID_PATTERN)) {
            throw new IllegalArgumentException("ETCD 快照上传需要有效的任务 ID 和规范 UUID");
        }
        if (loginUid == null || !loginUid.matches("0|[1-9][0-9]{0,9}") || Long.parseLong(loginUid) > 4294967294L) {
            throw new IllegalArgumentException("ETCD 快照上传需要已验证的登录 UID");
        }
        if (systemRoot == null || (!systemRoot.isEmpty()
                && !SshService.normalizeRemoteDirectory(systemRoot).equals(systemRoot))) {
            throw new IllegalArgumentException("测试系统根目录无效");
        }
        String root = RemoteFilePolicy.quote(systemRoot);
        return "system_root=" + root + "\nlogin_uid=" + loginUid + "\ntools="
                + RemoteFilePolicy.quote(systemRoot + "/var/lib/kubefoundry/jobs/" + jobId + "/etcd-restore/tools")
                + "\nstage=" + RemoteFilePolicy.quote(systemRoot + "/tmp/kubefoundry-etcd-import-" + jobId + "-" + importId)
                + "\n" + POLICY;
    }

    private static final String POLICY = """
            set -euo pipefail
            umask 077
            upload="$tools/snapshot.upload"
            target="$tools/snapshot.db"
            payload="$stage/payload"
            fail() { printf 'KF_FILE_ERROR: %s: %s\\n' "$1" "$2" >&2; exit 73; }
            root_chain() {
                local path="$1" create="$2" current="${system_root:-/}" segment mode
                local -a segments
                [[ "$path" = "$system_root/"* ]] || fail "$path" '目标越界'
                [ -d "$current" ] && [ ! -L "$current" ] || fail "$current" '根目录异常'
                [ "$(stat -c '%u' -- "$current")" = 0 ] || fail "$current" '根目录必须属于 root'
                mode=$(stat -c '%a' -- "$current")
                (( (8#$mode & 0022) == 0 )) || fail "$current" '根目录可被其他账号写入'
                IFS=/ read -r -a segments <<< "${path#"$system_root/"}"
                for segment in "${segments[@]}"; do
                    [ -n "$segment" ] && [ "$segment" != . ] && [ "$segment" != .. ] || fail "$path" '非法目录片段'
                    current="${current%/}/$segment"
                    [ ! -L "$current" ] || fail "$current" '目录为符号链接'
                    if [ ! -e "$current" ]; then
                        [ "$create" = 1 ] || fail "$current" '目录不存在'
                        mkdir -m 0700 -- "$current" || fail "$current" '创建目录失败'
                    fi
                    [ -d "$current" ] && [ "$(stat -c '%u' -- "$current")" = 0 ] || fail "$current" '目录必须属于 root'
                    mode=$(stat -c '%a' -- "$current")
                    (( (8#$mode & 0022) == 0 )) || fail "$current" '目录可被其他账号写入'
                done
                [ "$(stat -c '%a' -- "$tools")" = 700 ] || fail "$tools" '快照工具目录必须为0700'
            }
            private_file() {
                local path="$1" owner="$2"
                [ -f "$path" ] && [ ! -L "$path" ] || fail "$path" '暂存不是非链接普通文件'
                [ "$(stat -c '%u:%a:%h' -- "$path")" = "$owner:600:1" ] || fail "$path" '文件属主、0600权限或硬链接数异常'
            }
            target_check() {
                [ ! -L "$target" ] || fail "$target" '快照目标为符号链接'
                if [ -e "$target" ]; then private_file "$target" 0; fi
            }
            tmp_check() {
                local tmp="$system_root/tmp" mode
                [ -d "$tmp" ] && [ ! -L "$tmp" ] && [ "$(stat -c '%u' -- "$tmp")" = 0 ] || fail "$tmp" '临时父目录异常'
                mode=$(stat -c '%a' -- "$tmp")
                if (( (8#$mode & 0022) != 0 )); then
                    (( (8#$mode & 01000) != 0 )) || fail "$tmp" '共享临时目录缺少sticky位'
                fi
            }
            stage_check() {
                tmp_check
                [ -d "$stage" ] && [ ! -L "$stage" ] || fail "$stage" '登录暂存不是普通目录'
                [ "$(stat -c '%u:%a' -- "$stage")" = "$login_uid:700" ] || fail "$stage" '登录暂存属主或0700权限异常'
                private_file "$payload" "$login_uid"
            }
            """;

    static final String PREPARE_ROOT = """
            root_chain "$tools" 1
            target_check
            [ ! -e "$upload" ] && [ ! -L "$upload" ] || fail "$upload" '上传暂存已存在，请先执行导入清理'
            if [ "$login_uid" != 0 ]; then
                tmp_check
                [ ! -e "$stage" ] && [ ! -L "$stage" ] || fail "$stage" '登录暂存已存在，请先执行导入清理'
            fi
            (set -C; : > "$upload") || fail "$upload" '无法独占创建上传暂存'
            chmod 0600 -- "$upload"
            private_file "$upload" 0
            """;

    static final String PREPARE_LOGIN = """
            [ "$(id -u)" = "$login_uid" ] || fail "$stage" '登录UID不匹配'
            tmp_check
            mkdir -m 0700 -- "$stage" || fail "$stage" '无法独占创建登录暂存'
            (set -C; : > "$payload") || fail "$payload" '无法独占创建登录暂存文件'
            chmod 0600 -- "$payload"
            stage_check
            """;

    static final String PLACE = """
            root_chain "$tools" 0
            private_file "$upload" 0
            target_check
            if [ "$login_uid" != 0 ]; then
                stage_check
                cat -- "$payload" > "$upload" || fail "$upload" '快照复制失败'
                private_file "$upload" 0
            fi
            mv -fT -- "$upload" "$target" || fail "$target" '快照原子放置失败'
            private_file "$target" 0
            """;

    static final String CLEANUP = """
            root_chain "$tools" 0
            if [ -e "$upload" ] || [ -L "$upload" ]; then
                private_file "$upload" 0
                rm -f -- "$upload" || fail "$upload" '删除上传暂存失败'
            fi
            if [ "$login_uid" != 0 ] && { [ -e "$stage" ] || [ -L "$stage" ]; }; then
                tmp_check
                [ -d "$stage" ] && [ ! -L "$stage" ] || fail "$stage" '登录暂存不是普通目录'
                [ "$(stat -c '%u:%a' -- "$stage")" = "$login_uid:700" ] || fail "$stage" '登录暂存属主或权限异常'
                if [ -e "$payload" ] || [ -L "$payload" ]; then
                    private_file "$payload" "$login_uid"
                    rm -f -- "$payload" || fail "$payload" '删除登录暂存失败'
                fi
                rmdir -- "$stage" || fail "$stage" '暂存目录非空或回收失败'
            fi
            """;
}
