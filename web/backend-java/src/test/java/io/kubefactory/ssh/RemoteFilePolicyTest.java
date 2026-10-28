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
    void acceptsOtherOwnersAndWritableParentDirectoriesForRootAndSudo() throws Exception {
        Path home = Files.createDirectory(temporary.resolve("app"));
        Files.setAttribute(home, "unix:uid", 1002);
        Path work = Files.createDirectory(home.resolve("k8s_install"));
        Path source = Files.writeString(temporary.resolve("source"), "uploaded");
        for (String permissions : java.util.List.of("rwx------", "rwxr-xr-x", "rwxrwxr-x", "rwxrwxrwx")) {
            Files.setPosixFilePermissions(home, java.nio.file.attribute.PosixFilePermissions.fromString(permissions));
            for (String uid : java.util.List.of("0", "1001")) {
                Path target = work.resolve("target-" + uid);
                assertThat(run(uid, work, "atomic_install " + q(source) + " " + q(target)).code()).isZero();
                assertThat(target).hasContent("uploaded");
            }
            assertThat(Files.getPosixFilePermissions(home)).isEqualTo(
                    java.nio.file.attribute.PosixFilePermissions.fromString(permissions));
            assertThat(Files.getAttribute(home, "unix:uid")).isEqualTo(1002);
        }
    }

    @Test
    void acceptsSymlinkedParentsForCreationAndAtomicUploads() throws Exception {
        Path actual = Files.createDirectory(temporary.resolve("actual"));
        Path link = Files.createSymbolicLink(temporary.resolve("app"), actual);
        Path missing = link.resolve("k8s_install/nested");
        assertThat(run("0", link, "checked_dir " + q(missing) + " 2").code()).isZero();
        assertThat(actual.resolve("k8s_install")).doesNotExist();
        Path source = Files.writeString(temporary.resolve("source"), "uploaded");
        assertThat(run("0", link, "atomic_install " + q(source) + " " + q(missing.resolve("target"))).code()).isZero();
        assertThat(actual.resolve("k8s_install/nested/target")).hasContent("uploaded");
        assertThat(Files.isSymbolicLink(link)).isTrue();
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
        assertThat(Files.getPosixFilePermissions(missing.getParent())).isEqualTo(
                java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    @Test
    void stillRejectsSymlinkFileTargetsSpecialFilesTraversalAndDirectoryObstructions() throws Exception {
        Path target = Files.writeString(temporary.resolve("target"), "untouched");
        Path link = Files.createSymbolicLink(temporary.resolve("link"), target);
        assertThat(run("0", temporary, "checked_file " + q(link)).code()).isEqualTo(73);
        assertThat(target).hasContent("untouched");
        assertThat(run("0", temporary, "mkfifo " + q(temporary.resolve("pipe"))
                + "\nchecked_file " + q(temporary.resolve("pipe"))).code()).isEqualTo(73);
        assertThat(run("0", temporary, "checked_dir " + q(temporary + "/../escape") + " 2").code()).isEqualTo(73);
        assertThat(run("0", temporary, "checked_dir relative/path 2").code()).isEqualTo(73);
        Result obstruction = run("0", temporary, "checked_dir " + q(target.resolve("nested")) + " 1");
        assertThat(obstruction.code()).isEqualTo(73);
        assertThat(obstruction.output()).contains(target.toString(), "路径不是普通目录");
    }

    @Test
    void acceptsEffectiveAclWriteAndKeepsExplicitModesForNewDirectories() throws Exception {
        assumeTrue(new ProcessBuilder("bash", "-c", "command -v setfacl").start().waitFor() == 0);
        Path acl = Files.createDirectory(temporary.resolve("acl"));
        Result write = run("0", acl, "setfacl -m u:1002:rwx " + q(acl) + "\nchecked_dir " + q(acl) + " 0");
        assertThat(write.code()).isZero();
        Path parent = Files.createDirectory(temporary.resolve("default-acl"));
        Path child = parent.resolve("child");
        Result create = run("0", parent, "setfacl -m d:u:1002:rwx " + q(parent)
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
        SshSession session = new SshSession(org.mockito.Mockito.mock(org.apache.sshd.client.session.ClientSession.class));
        session.rootContext(uid);
        session.workDirectory(work.toString());
        String script = RemoteFilePolicy.script(session) + command;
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
