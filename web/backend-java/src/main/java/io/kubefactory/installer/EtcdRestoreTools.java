package io.kubefactory.installer;

import io.kubefactory.ssh.SshService;
import io.kubefactory.ssh.SshSession;
import java.io.IOException;
import java.time.Duration;
import org.springframework.stereotype.Component;

/** 从发行包分发固定架构工具，任务工具保留作诊断。 */
@Component
public class EtcdRestoreTools {
    private final SshService ssh;
    private final EtcdRestoreScripts scripts;
    public EtcdRestoreTools(SshService ssh, EtcdRestoreScripts scripts) {
        this.ssh = ssh;
        this.scripts = scripts;
    }

    public Stage job(SshSession session, String architecture, long jobId) throws IOException {
        if (jobId < 1) throw new IllegalArgumentException("恢复任务 ID 无效");
        String directory = "/var/lib/kubefactory/jobs/" + jobId + "/etcd-restore/tools";
        Stage stage = new Stage(session, directory);
        upload(stage, architecture);
        return stage;
    }

    private void upload(Stage stage, String architecture) throws IOException {
        // SFTP 上传前准备受管目标目录，只检查工具目录自身。
        String prepare = directoryGuard(stage.directory);
        if (ssh.execute(stage.session, prepare, Duration.ofSeconds(60)).exitCode() != 0) {
            throw new IOException("受管恢复工具目录不安全");
        }
        ssh.upload(stage.session, scripts.yq(architecture), stage.directory + "/yq");
        var tool = scripts.tool(architecture);
        if (tool != null) {
            stage.etcdutl = stage.directory + "/etcdutl";
            ssh.upload(stage.session, tool, stage.etcdutl);
        }
        String command = "set -e; chmod 0700 -- " + RuntimeEnvRenderer.shellQuote(stage.directory)
                + "; chmod 0755 -- " + RuntimeEnvRenderer.shellQuote(stage.directory + "/yq")
                + (stage.etcdutl.isEmpty() ? "" : " " + RuntimeEnvRenderer.shellQuote(stage.etcdutl));
        if (ssh.execute(stage.session, command, Duration.ofSeconds(60)).exitCode() != 0) {
            throw new IOException("受管恢复工具权限设置失败");
        }
    }

    private static String directoryGuard(String directory) {
        return "set -e; umask 077; test \"$(/usr/bin/id -u)\" = 0; path="
                + RuntimeEnvRenderer.shellQuote(directory) + "; "
                + "mkdir -p -m 0700 -- \"$path\"; "
                + "[ -d \"$path\" ] && [ ! -L \"$path\" ] "
                + "&& [ \"$(stat -c %u -- \"$path\")\" = 0 ] || exit 73; "
                + "mode=$(stat -c %a -- \"$path\"); (( (8#$mode & 0022) == 0 )) || exit 73;";
    }

    public final class Stage {
        private final SshSession session;
        private final String directory;
        private String etcdutl;
        private Stage(SshSession session, String directory) {
            this.session = session;
            this.directory = directory;
            this.etcdutl = "";
        }
        public String directory() { return directory; }
        public String etcdutl() { return etcdutl; }
    }
}
