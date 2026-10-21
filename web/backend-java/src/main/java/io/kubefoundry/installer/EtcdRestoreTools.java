package io.kubefoundry.installer;

import io.kubefoundry.ssh.SshCommandResult;
import io.kubefoundry.ssh.SshService;
import io.kubefoundry.ssh.SshSession;
import java.io.IOException;
import java.time.Duration;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** 从发行包分发固定架构工具；列表暂存自动清理，任务工具保留作诊断。 */
@Component
public class EtcdRestoreTools {
    private final SshService ssh;
    private final EtcdRestoreScripts scripts;
    public EtcdRestoreTools(SshService ssh, EtcdRestoreScripts scripts) {
        this.ssh = ssh;
        this.scripts = scripts;
    }

    public Stage inspection(SshSession session, String architecture) throws IOException {
        Stage stage = new Stage(session, "/var/lib/kubefoundry/etcd-inspect/" + UUID.randomUUID(), "", true);
        try {
            upload(stage, architecture, false);
            return stage;
        } catch (IOException | RuntimeException exception) {
            try { stage.close(); } catch (IOException cleanup) { exception.addSuppressed(cleanup); }
            throw exception;
        }
    }

    public Stage job(SshSession session, String architecture, long jobId) throws IOException {
        if (jobId < 1) throw new IllegalArgumentException("恢复任务 ID 无效");
        String directory = "/var/lib/kubefoundry/jobs/" + jobId + "/etcd-restore/tools";
        Stage stage = new Stage(session, directory, "", false);
        upload(stage, architecture, true);
        return stage;
    }

    private void upload(Stage stage, String architecture, boolean includeEtcdutl) throws IOException {
        // SFTP 上传之前逐段创建/验证受管父目录，不能先写入可被普通账号置换的目录。
        String prepare = directoryGuard(stage.directory, true);
        if (ssh.execute(stage.session, prepare, Duration.ofSeconds(60)).exitCode() != 0) {
            throw new IOException("受管恢复工具目录不安全");
        }
        ssh.upload(stage.session, scripts.yq(architecture), stage.directory + "/yq");
        if (includeEtcdutl) {
            var tool = scripts.tool(architecture);
            if (tool != null) {
                stage.etcdutl = stage.directory + "/etcdutl";
                ssh.upload(stage.session, tool, stage.etcdutl);
            }
        }
        String command = "set -e; chmod 0700 -- " + RuntimeEnvRenderer.shellQuote(stage.directory)
                + "; chmod 0755 -- " + RuntimeEnvRenderer.shellQuote(stage.directory + "/yq")
                + (stage.etcdutl.isEmpty() ? "" : " " + RuntimeEnvRenderer.shellQuote(stage.etcdutl));
        if (ssh.execute(stage.session, command, Duration.ofSeconds(60)).exitCode() != 0) {
            throw new IOException("受管恢复工具权限设置失败");
        }
    }

    private static String directoryGuard(String directory, boolean create) {
        return "set -e; umask 077; test \"$(/usr/bin/id -u)\" = 0; path="
                + RuntimeEnvRenderer.shellQuote(directory) + "; current=; "
                + "IFS=/ read -r -a parts <<< \"$path\"; for part in \"${parts[@]}\"; do "
                + "[ -n \"$part\" ] || continue; current=\"$current/$part\"; "
                + (create ? "if [ ! -e \"$current\" ] && [ ! -L \"$current\" ]; then mkdir -m 0700 -- \"$current\"; fi; " : "")
                + "[ -d \"$current\" ] && [ ! -L \"$current\" ] "
                + "&& [ \"$(stat -c %u -- \"$current\")\" = 0 ] || exit 73; "
                + "mode=$(stat -c %a -- \"$current\"); (( (8#$mode & 0022) == 0 )) || exit 73; done";
    }

    public final class Stage implements AutoCloseable {
        private final SshSession session;
        private final String directory;
        private String etcdutl;
        private final boolean temporary;
        private Stage(SshSession session, String directory, String etcdutl, boolean temporary) {
            this.session = session;
            this.directory = directory;
            this.etcdutl = etcdutl;
            this.temporary = temporary;
        }
        public String directory() { return directory; }
        public String etcdutl() { return etcdutl; }
        @Override public void close() throws IOException {
            if (!temporary) return;
            String command = "set -e; directory=" + RuntimeEnvRenderer.shellQuote(directory) + "; "
                    + "if [ ! -e \"$directory\" ] && [ ! -L \"$directory\" ]; then exit 0; fi; "
                    + directoryGuard(directory, false) + "; "
                    + "rm -rf --one-file-system -- \"$directory\"";
            SshCommandResult result = ssh.execute(session, command, Duration.ofSeconds(60));
            if (result.exitCode() != 0) throw new IOException("受管备份列表工具暂存目录清理失败");
        }
    }
}
