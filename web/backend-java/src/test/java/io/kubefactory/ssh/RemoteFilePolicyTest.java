package io.kubefactory.ssh;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 执行真实 Linux Bash/权限检查，避免仅断言生成的命令文本。 */
class RemoteFilePolicyTest {
    @TempDir Path temporary;

    @BeforeEach
    void requireLinuxRoot() throws Exception {
        assumeTrue(System.getProperty("os.name").equals("Linux"), "需要 Linux 权限语义");
        assumeTrue(((Number) Files.getAttribute(temporary, "unix:uid")).intValue() == 0, "需要测试专用 root 环境");
        Files.setPosixFilePermissions(temporary, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    @Test
    void completePrecheckReportsPassAndSpecificFailureWithoutNestedArithmeticParsing() throws Exception {
        Path home = Files.createDirectory(temporary.resolve("app"));
        Files.setAttribute(home, "unix:uid", 1001);
        Path work = Files.createDirectory(home.resolve("k8s_install"));
        String command = "export KF_SSH_LOGIN_UID=1001\n" + RemoteFilePolicy.precheckCommand(work.toString());
        Result pass = bash(command);
        assertThat(pass.code()).isZero();
        assertThat(pass.output()).contains("__KF__WORK_PATH=pass").doesNotContain("WORK_PATH=fail");
        Files.setAttribute(home, "unix:uid", 1002);
        Result fail = bash(command);
        assertThat(fail.code()).isZero();
        assertThat(fail.output()).contains("__KF__WORK_PATH=fail", "__KF__WORK_PATH_DETAIL=KF_FILE_ERROR:",
                home.toString(), "UID=1002");
    }

    @Test
    void acceptsLoginOwnedParentAndRootOwnedWorkDirectoryOnlyInConfiguredScope() throws Exception {
        Path home = Files.createDirectory(temporary.resolve("app"));
        Files.setAttribute(home, "unix:uid", 1001);
        Path work = Files.createDirectory(home.resolve("k8s_install"));
        assertThat(run("1001", work, "checked_dir " + q(work) + " 0").code()).isZero();
        Result outside = run("1001", temporary.resolve("other"), "checked_dir " + q(work) + " 0");
        assertThat(outside.code()).isEqualTo(73);
        assertThat(outside.output()).contains(home.toString(), "UID=1001");
        assertThat(run("0", work, "checked_dir " + q(work) + " 0").code()).isEqualTo(73);
        Result other = run("1002", work, "checked_dir " + q(work) + " 0");
        assertThat(other.code()).isEqualTo(73);
    }

    @Test
    void rootAndSudoUseSameRulesForRootOwnedDirectoriesAndTmp() throws Exception {
        for (String uid : java.util.List.of("0", "1001")) {
            assertThat(run(uid, temporary, "checked_dir " + q(temporary) + " 0\nchecked_dir /tmp 0").code()).isZero();
        }
    }

    @Test
    void preflightDoesNotCreateMissingDirectoriesAndCreationUsesRoot() throws Exception {
        Path missing = temporary.resolve("missing/nested");
        assertThat(run("1001", temporary, "checked_dir " + q(missing) + " 2").code()).isZero();
        assertThat(missing.getParent()).doesNotExist();
        assertThat(run("1001", temporary, "checked_dir " + q(missing) + " 1").code()).isZero();
        assertThat(Files.getAttribute(missing, "unix:uid")).isEqualTo(0);
        assertThat(Files.getPosixFilePermissions(missing)).isEqualTo(
                java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    @Test
    void refusesWritableParentsSymlinksSpecialFilesAndTraversal() throws Exception {
        Path shared = Files.createDirectory(temporary.resolve("shared"));
        Files.setPosixFilePermissions(shared, java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwxr-x"));
        assertThat(run("1001", shared, "checked_dir " + q(shared) + " 0").output()).contains("允许组或其他账号写入");
        Path link = Files.createSymbolicLink(temporary.resolve("link"), temporary);
        assertThat(run("0", temporary, "checked_dir " + q(link) + " 0").code()).isEqualTo(73);
        assertThat(run("0", temporary, "checked_file " + q(link)).code()).isEqualTo(73);
        assertThat(run("0", temporary, "mkfifo " + q(temporary.resolve("pipe"))
                + "\nchecked_file " + q(temporary.resolve("pipe"))).code()).isEqualTo(73);
        assertThat(run("0", temporary, "checked_dir " + q(temporary + "/../escape") + " 2").code()).isEqualTo(73);
    }

    @Test
    void effectiveAclWriteIsRejectedAndDefaultAclCannotBroadenCreatedPermissions() throws Exception {
        assumeTrue(new ProcessBuilder("bash", "-c", "command -v setfacl").start().waitFor() == 0);
        Path acl = Files.createDirectory(temporary.resolve("acl"));
        Result write = run("1001", acl, "setfacl -m u:1002:rwx " + q(acl) + "\nchecked_dir " + q(acl) + " 0");
        assertThat(write.code()).isEqualTo(73);
        Path parent = Files.createDirectory(temporary.resolve("default-acl"));
        Path child = parent.resolve("child");
        Result create = run("1001", parent, "setfacl -m d:u:1002:rwx " + q(parent)
                + "\nchecked_dir " + q(child) + " 1\nstat -c '%a' " + q(child));
        assertThat(create.code()).isZero();
        assertThat(create.output()).contains("755");
    }

    @Test
    void atomicInstallPreservesOriginalOnFailureAndHandlesQuotedPaths() throws Exception {
        Path source = Files.writeString(temporary.resolve("source ' $.txt"), "replacement");
        Path target = Files.writeString(temporary.resolve("target ' $.txt"), "original");
        assertThat(run("0", temporary, "atomic_install " + q(temporary.resolve("missing")) + " " + q(target)).code()).isEqualTo(73);
        assertThat(target).hasContent("original");
        assertThat(run("1001", temporary, "atomic_install " + q(source) + " " + q(target)).code()).isZero();
        assertThat(target).hasContent("replacement");
        Path outside = Files.writeString(temporary.resolve("outside"), "sentinel");
        Files.delete(target);
        Files.createSymbolicLink(target, outside);
        assertThat(run("0", temporary, "atomic_install " + q(source) + " " + q(target)).code()).isEqualTo(73);
        assertThat(outside).hasContent("sentinel");
        try (var paths = Files.list(temporary)) {
            assertThat(paths.noneMatch(path -> path.getFileName().toString().startsWith(".kubefactory-upload."))).isTrue();
        }
    }

    @Test
    void spaceChecksCombineRequirementsOnSamePartitionAndRejectBeforeCreatingFiles() throws Exception {
        Result result = run("1001", temporary, FileTransferPreflight.CAPACITY_SCRIPT
                + "reserve_space /tmp 1152921504606846976 1\nreserve_space " + q(temporary)
                + " 42 1\nverify_space\n");
        assertThat(result.code()).isEqualTo(73);
        assertThat(result.output()).contains("空间不足", "暂存和目标文件");
        try (var paths = Files.list(temporary)) { assertThat(paths.count()).isZero(); }
    }

    private Result run(String uid, Path work, String command) throws Exception {
        String script = "login_uid=" + uid + "\nwork_root=" + q(work) + "\n" + RemoteFilePolicy.SCRIPT + command;
        return bash(script);
    }

    private Result bash(String script) throws Exception {
        Process process = new ProcessBuilder("/bin/bash", "-c", script).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Result(process.waitFor(), output);
    }

    private static String q(Object value) { return RemoteFilePolicy.quote(value.toString()); }
    private record Result(int code, String output) { }
}
