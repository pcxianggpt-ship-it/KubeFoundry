package io.kubefactory.ssh;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.digest.BuiltinDigests;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 仅供专用临时账号和临时目录的显式现场验收；环境由外层工具创建并清理。 */
@EnabledIfEnvironmentVariable(named = "KF_PRIVILEGE_HOSTS", matches = ".+")
class SshPrivilegeAcceptanceTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    @TempDir Path local;

    @Test
    void verifiesRealSudoExecutionTransfersAndRevokedPermissions() throws Exception {
        String user = required("KF_PRIVILEGE_USER");
        String directory = required("KF_PRIVILEGE_DIRECTORY");
        String rule = required("KF_PRIVILEGE_SUDOERS");
        assertThat(user).matches("kf033t_[a-f0-9]{12}");
        assertThat(directory).matches("/root/kubefactory-v033-privilege\\.[a-f0-9]{12}");
        assertThat(rule).isEqualTo("/etc/sudoers.d/" + user);
        Map<String, List<String>> fingerprints = new ObjectMapper().readValue(
                required("KF_PRIVILEGE_FINGERPRINTS"), new TypeReference<>() { });
        char[] password = required("KF_PRIVILEGE_PASSWORD").toCharArray();
        char[] rootPassword = required("KF_PRIVILEGE_ROOT_PASSWORD").toCharArray();
        try {
            for (String host : required("KF_PRIVILEGE_HOSTS").split(",")) {
                List<String> accepted = fingerprints.get(host);
                assertThat(accepted).isNotEmpty();
                try (SshClientFactory clients = new SshClientFactory((session, address, key) ->
                        accepted.contains(KeyUtils.getFingerPrint(BuiltinDigests.sha256, key)))) {
                    SshConnectionSpec spec = new SshConnectionSpec(host, 22, user, TIMEOUT, TIMEOUT);
                    SshConnectionSpec rootSpec = new SshConnectionSpec(host, 22,
                            required("KF_PRIVILEGE_ROOT_USER"), TIMEOUT, TIMEOUT);
                    try (SshSession root = clients.connectWithPassword(rootSpec, rootPassword);
                         SshSession session = clients.connectWithPassword(spec, password)) {
                        SshService ssh = new SshService();
                        ssh.requireRootAccess(root);
                        assertThat(root.usesSudo()).isFalse();
                        ssh.requireRootAccess(session);
                        assertThat(session.loginUid()).isNotEqualTo("0");
                        assertThat(session.usesSudo()).isTrue();
                        assertThat(ssh.executeAsLogin(session, "/usr/bin/id -u", TIMEOUT).stdout().trim())
                                .isEqualTo(session.loginUid());
                        assertThat(ssh.execute(session, "/usr/bin/id -u; printf '%s' \"$HOME\"", TIMEOUT).stdout())
                                .isEqualTo("0\n/root");
                        Path source = Files.writeString(local.resolve("runtime.env"), "第一版\n");
                        // root 直传使用目标目录临时文件；不经过登录用户 /tmp 暂存。
                        ssh.upload(root, source, directory + "/root-upload.env");
                        Path rootDownload = local.resolve(host + "-root.env");
                        ssh.download(root, directory + "/root-upload.env", rootDownload);
                        assertThat(Files.readString(rootDownload)).isEqualTo("第一版\n");
                        assertThat(ssh.execute(root, "chmod 0600 " + q(directory + "/root-upload.env"), TIMEOUT).exitCode()).isZero();
                        ssh.upload(root, source, directory + "/root-upload.env");
                        assertThat(ssh.execute(root, "stat -c '%a' " + q(directory + "/root-upload.env"), TIMEOUT)
                                .stdout().trim()).isEqualTo("600");
                        ssh.upload(session, source, directory + "/runtime.env");
                        Files.writeString(source, "第二版\n");
                        ssh.upload(session, source, directory + "/runtime.env");
                        assertThat(ssh.execute(root, "stat -c '%u' " + q(directory + "/runtime.env"), TIMEOUT)
                                .stdout().trim()).isEqualTo("0");
                        Path downloaded = local.resolve(host + "/nested/runtime.env");
                        ssh.download(session, directory + "/runtime.env", downloaded);
                        assertThat(Files.readString(downloaded)).isEqualTo("第二版\n");
                        Path tree = Files.createDirectories(local.resolve(host + "/tree/nested"));
                        Files.writeString(tree.resolve("quoted ' file.txt"), "目录内容\n");
                        ssh.uploadDirectory(session, tree.getParent(), directory + "/resources");
                        ssh.download(session, directory + "/resources/nested/quoted ' file.txt", downloaded);
                        assertThat(Files.readString(downloaded)).isEqualTo("目录内容\n");
                        assertThat(ssh.execute(root, "printf 'sentinel' > " + q(directory + "/outside")
                                + "; ln -s outside " + q(directory + "/link"), TIMEOUT).exitCode()).isZero();
                        assertThatThrownBy(() -> ssh.upload(session, source, directory + "/link"))
                                .isInstanceOf(java.io.IOException.class);
                        assertThatThrownBy(() -> ssh.download(session, directory + "/link", downloaded))
                                .isInstanceOf(java.io.IOException.class);
                        assertThat(ssh.execute(root, "cat " + q(directory + "/outside"), TIMEOUT).stdout())
                                .isEqualTo("sentinel");
                        // 本次故障对应场景：用户所有的 home，root 所有的安装工作目录。
                        String homeWork = "/home/" + user + "/k8s_install";
                        session.workDirectory(homeWork);
                        ssh.ensureDirectories(session, List.of(homeWork));
                        assertThat(ssh.execute(root, "stat -c '%u' " + q(homeWork), TIMEOUT).stdout().trim())
                                .isEqualTo("0");
                        ssh.upload(session, source, homeWork + "/runtime.env");
                        ssh.uploadDirectory(session, tree.getParent(), homeWork + "/04.registry");
                        ssh.download(session, homeWork + "/04.registry/nested/quoted ' file.txt", downloaded);
                        assertThat(Files.readString(downloaded)).isEqualTo("目录内容\n");
                        assertThat(ssh.execute(root, "mkdir -m 0755 " + q(homeWork + "/foreign")
                                + "; chown 65534 " + q(homeWork + "/foreign"), TIMEOUT).exitCode()).isZero();
                        assertThatThrownBy(() -> ssh.upload(session, source, homeWork + "/foreign/runtime.env"))
                                .isInstanceOf(java.io.IOException.class)
                                .hasMessageContaining(homeWork + "/foreign").hasMessageContaining("UID=65534");
                        assertThat(ssh.execute(root, "find " + q(directory) + " " + q(homeWork)
                                + " -name '.kubefactory-upload.*' -print", TIMEOUT).stdout()).isEmpty();
                        AtomicLong first = new AtomicLong();
                        StringBuffer output = new StringBuffer();
                        assertThat(ssh.executeStreaming(session, "printf '权限输出\\n'; sleep 2; printf '结束'",
                                TIMEOUT, (stream, text) -> {
                                    first.compareAndSet(0, System.nanoTime()); output.append(text);
                                }).exitCode()).isZero();
                        assertThat(System.nanoTime() - first.get()).isGreaterThan(Duration.ofSeconds(1).toNanos());
                        assertThat(output.toString()).isEqualTo("权限输出\n结束");
                        assertThat(ssh.executeAsLogin(session,
                                "find /tmp -maxdepth 1 -type d -user " + q(user)
                                        + " -name 'kubefactory-transfer.*' -print", TIMEOUT).stdout()).isEmpty();

                        // 撤销授权后，既有会话执行失败；新会话和重新准入也必须失败。
                        assertThat(ssh.execute(root, "rm -f -- " + q(rule), TIMEOUT).exitCode()).isZero();
                        assertThat(ssh.execute(session, "printf should-not-run", TIMEOUT).exitCode()).isNotZero();
                        assertThatThrownBy(() -> ssh.requireRootAccess(session)).isInstanceOf(SshPrivilegeException.class);
                        assertThat(session.hasRootContext()).isFalse();
                        try (SshSession denied = clients.connectWithPassword(spec, password)) {
                            assertThatThrownBy(() -> ssh.requireRootAccess(denied)).isInstanceOf(SshPrivilegeException.class);
                        }
                        String limited = user + " ALL=(root) NOPASSWD: /usr/bin/true\n";
                        assertThat(ssh.execute(root, "umask 077; printf '%s' " + q(limited) + " > " + q(rule)
                                + "; chmod 0440 " + q(rule) + "; visudo -cf " + q(rule), TIMEOUT).exitCode()).isZero();
                        try (SshSession restricted = clients.connectWithPassword(spec, password)) {
                            assertThatThrownBy(() -> ssh.requireRootAccess(restricted))
                                    .isInstanceOf(SshPrivilegeException.class);
                        }
                    }
                }
            }
        } finally {
            Arrays.fill(password, '\0');
            Arrays.fill(rootPassword, '\0');
        }
    }

    private static String q(String value) { return AuthorizedKeysService.shellQuote(value); }
    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("缺少验收环境变量: " + name);
        return value;
    }
}
