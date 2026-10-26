package io.kubefactory.installer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EtcdRestoreScriptsTest {
    @TempDir Path root;

    @Test
    void prefersIndependentRuntimeMediaAndPreservesLegacyToolsCompatibility() throws Exception {
        Files.createDirectories(root.resolve("scripts/steps"));
        Path media = Files.createDirectories(root.resolve("kube-media/02.container_runtime"));
        Path legacy = Files.createDirectories(root.resolve("tools"));
        Files.writeString(media.resolve("yq_linux_amd64"), "media yq");
        Files.writeString(media.resolve("etcdutl-amd64"), "media etcdutl");
        Files.writeString(legacy.resolve("yq_linux_amd64"), "legacy yq");
        Files.writeString(legacy.resolve("etcdutl-3.5.15-amd64"), "legacy etcdutl");
        var scripts = new EtcdRestoreScripts(root.toString());
        assertThat(scripts.yq("amd64")).isEqualTo(media.resolve("yq_linux_amd64"));
        assertThat(scripts.tool("amd64")).isEqualTo(media.resolve("etcdutl-amd64"));
        Files.delete(media.resolve("yq_linux_amd64"));
        Files.delete(media.resolve("etcdutl-amd64"));
        assertThat(scripts.yq("amd64")).isEqualTo(legacy.resolve("yq_linux_amd64"));
        assertThat(scripts.tool("amd64")).isEqualTo(legacy.resolve("etcdutl-3.5.15-amd64"));
    }

    @Test
    void reportsMissingMediaAndRejectsUnsupportedArchitectures() throws Exception {
        Files.createDirectories(root.resolve("scripts/steps"));
        var scripts = new EtcdRestoreScripts(root.toString());
        assertThat(scripts.tool("arm64")).isNull();
        assertThatThrownBy(() -> scripts.yq("arm64")).hasMessageContaining("kube-media/02.container_runtime/yq_linux_arm64");
        assertThatThrownBy(() -> scripts.yq("x86_64")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> scripts.tool("x86_64")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void serverDeadlineAndRollbackGraceFinishBeforeTheSshWaitAndClearTestOverrides() throws Exception {
        Path script = root.resolve("scripts/steps/restore/restore-etcd.sh");
        Files.createDirectories(script.getParent());
        Files.writeString(script, "printf 'managed script\\n'\n");
        var scripts = new EtcdRestoreScripts(root.toString());
        assertThat(scripts.command(Map.of("KF_RESTORE_ACTION", "restore", "KF_RESTORE_JOB_ID", "99")))
                .contains("unset KF_SYSTEM_ROOT", "exec timeout --signal=TERM --kill-after=10m 45m /bin/bash -p -c",
                        "export KF_RESTORE_JOB_ID='99'");
        assertThat(scripts.command(Map.of("KF_RESTORE_ACTION", "list")))
                .contains("--kill-after=30s 9m").doesNotContain("--kill-after=10m 45m");
        assertThatThrownBy(() -> scripts.command(Map.of("BASH_ENV", "unmanaged")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
