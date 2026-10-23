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
