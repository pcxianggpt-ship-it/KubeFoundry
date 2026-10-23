package io.kubefactory.installer;

import io.kubefactory.cluster.Cluster;
import io.kubefactory.cluster.Node;
import io.kubefactory.cluster.RedisPasswordService;
import io.kubefactory.credential.RegistryCredentialService;
import io.kubefactory.job.JobService;
import io.kubefactory.job.JobLogService;
import io.kubefactory.job.JobStep;
import io.kubefactory.job.EventService;
import io.kubefactory.ssh.SshClientFactory;
import io.kubefactory.ssh.SshConnectionSpec;
import io.kubefactory.ssh.SshService;
import io.kubefactory.ssh.SshSession;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Assumptions;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.common.keyprovider.KeyPairProvider;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.command.AbstractCommandSupport;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;

class RemoteStepRunnerTest {

    @TempDir
    Path temporaryDirectory;

    SshServer server;
    SshClientFactory clients;
    Path remoteRoot;
    List<String> commands;
    Map<String, AtomicInteger> verificationCalls;
    KeyPair clientKey;
    Cluster cluster;
    Node node;
    java.util.concurrent.CountDownLatch releaseLive;

    @BeforeEach
    void startServer() throws Exception {
        remoteRoot = Files.createDirectory(temporaryDirectory.resolve("remote"));
        commands = new CopyOnWriteArrayList<>();
        verificationCalls = new ConcurrentHashMap<>();
        releaseLive = new java.util.concurrent.CountDownLatch(1);
        server = SshServer.setUpDefaultServer();
        server.setPort(0);
        KeyPairProvider hostKeys = new SimpleGeneratorHostKeyProvider(
                temporaryDirectory.resolve("host-key.ser"));
        server.setKeyPairProvider(hostKeys);
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        clientKey = generator.generateKeyPair();
        server.setPublickeyAuthenticator((username, key, session) -> true);
        server.setCommandFactory((channel, command) -> new TestCommand(command));
        server.setSubsystemFactories(List.of(new SftpSubsystemFactory.Builder().build()));
        server.setFileSystemFactory(new VirtualFileSystemFactory(remoteRoot));
        server.start();
        clients = new SshClientFactory((session, address, key) -> true);

        cluster = new Cluster("runner-test");
        cluster.update(null, null, "1.29.3", "10.244.0.0/16", "10.96.0.0/12",
                "registry", "10.0.0.9", 5000, null);
        node = RuntimeEnvRendererTest.node(
                cluster, "cp-a", "127.0.0.1", "control_plane", "amd64");
        node.update(null, null, null, null, "root", server.getPort());
    }

    @AfterEach
    void stopServer() throws IOException {
        if (clients != null) clients.close();
        if (server != null) server.stop(true);
    }

    @Test
    void createsRemoteDirectoryThenUploadsRuntimeAndScriptAndCapturesOutput() throws Exception {
        Path script = temporaryDirectory.resolve("step.sh");
        Files.writeString(script, "#!/bin/bash\nprintf 'script must not run locally\\n'\n",
                StandardCharsets.UTF_8);
        InstallStep step = new InstallStep(
                "test-step", "测试步骤", "test", "primary_control_plane", script, null,
                "serial", 1, true, List.of(), List.of(), List.of(), "printf verified", "kubemate");
        RemoteStepRunner runner = runner();

        JobService.NodeOutcome outcome = runner.run(
                42L, cluster, List.of(node), node, step);

        assertThat(outcome.success()).isTrue();
        assertThat(outcome.exitCode()).isZero();
        assertThat(outcome.message()).isEqualTo("执行成功");
        assertThat(outcome.logPath()).isEqualTo(temporaryDirectory.resolve(
                "data/jobs/42/logs/test-step/cp-a.log").toAbsolutePath().normalize().toString());
        assertThat(Path.of(outcome.logPath())).hasContent("stdout\nstderr\n");
        assertThat(commands).hasSize(3);
        assertThat(commands.get(0)).startsWith("bash -lc ").contains("mkdir -p");
        assertThat(commands.get(1)).contains("chmod -R go-rwx --", "/tmp/kubefactory/jobs/42");
        assertThat(commands.get(2)).startsWith("bash -lc ")
                .contains("/tmp/kubefactory/jobs/42/steps/test-step/cp-a/")
                .contains("source ./runtime.env")
                .contains("bash ./step.sh")
                .contains("printf verified");
        Path remoteStep = remoteRoot.resolve("tmp/kubefactory/jobs/42/steps/test-step/cp-a");
        assertThat(remoteStep.resolve("runtime.env")).isRegularFile();
        assertThat(Files.readString(remoteStep.resolve("runtime.env")))
                .contains("export KF_COMPONENT_GROUP_KEY='kubemate'",
                        "export KF_VERIFY_ROLLOUT_TIMEOUT='300s'");
        assertThat((Duration) ReflectionTestUtils.getField(RemoteStepRunner.class, "VERIFICATION_TIMEOUT"))
                .isGreaterThan(Duration.ofMinutes(5));
        assertThat(remoteStep.resolve("step.sh")).hasSameTextualContentAs(script);
        Path evidence = temporaryDirectory.resolve("data/jobs/42/evidence/test-step/cp-a");
        assertThat(evidence.resolve("runtime.env")).isRegularFile();
        assertThat(evidence.resolve("step.sh")).hasSameTextualContentAs(script);
        assertThat(evidence.resolve("execution.log")).hasContent("stdout\nstderr\n");
        assertThat(Files.readString(evidence.resolve("result.properties")))
                .contains("success=true", "exit_code=0", "step_key=test-step");
        assertThat(Files.readString(evidence.resolve("checksums.sha256")))
                .contains("runtime.env", "step.sh", "execution.log", "result.properties");
    }

    @Test
    void skipsSatisfiedStepBeforeResolvingOrUploadingInstallResources() throws Exception {
        Path script = temporaryDirectory.resolve("pre-satisfied-step.sh");
        Path verify = temporaryDirectory.resolve("pre-satisfied-verify.sh");
        Path missingResource = temporaryDirectory.resolve("must-not-be-resolved.tgz");
        Files.writeString(script, "#!/bin/bash\n", StandardCharsets.UTF_8);
        Files.writeString(verify, "#!/bin/bash\nexit 0\n", StandardCharsets.UTF_8);
        InstallStep step = InstallStep.script(
                "pre-satisfied", "已安装步骤", "test", "primary_control_plane", script,
                "serial", 1, true,
                List.of(InstallStep.Resource.local(missingResource, "file", "/tmp/missing.tgz")),
                List.of(), List.of(), "").withVerification(verify);

        JobService.NodeOutcome outcome = runner().run(42L, cluster, List.of(node), node, step);

        assertThat(outcome.success()).isTrue();
        assertThat(outcome.status()).isEqualTo("skipped");
        assertThat(outcome.message()).isEqualTo("PREVERIFY_SATISFIED");
        assertThat(outcome.verificationPhase()).isEqualTo("before");
        assertThat(commands).noneMatch(command -> command.contains("bash ./step.sh"));
        Path remoteStep = remoteRoot.resolve("tmp/kubefactory/jobs/42/steps/pre-satisfied/cp-a");
        assertThat(remoteStep.resolve("verify.sh")).isRegularFile();
        assertThat(remoteStep.resolve("step.sh")).doesNotExist();
        Path evidence = temporaryDirectory.resolve("data/jobs/42/evidence/pre-satisfied/cp-a");
        assertThat(evidence.resolve("verification-before.properties"))
                .hasContent("phase=before\nexit_code=0\n");
    }

    @Test
    void transfersRedisPasswordOutsideEvidenceAndCleansItOnSuccessFailureAndSkip() throws Exception {
        ReflectionTestUtils.setField(cluster, "id", 1L);
        RedisPasswordService passwords = mock(RedisPasswordService.class);
        Path script = temporaryDirectory.resolve("redis-step.sh");
        Path verify = temporaryDirectory.resolve("redis-verify.sh");
        Files.writeString(script, "#!/bin/bash\nexit 0\n");
        Files.writeString(verify, "#!/bin/bash\nexit 0\n");
        InstallStep step = InstallStep.script("43-install-redis-sentinel", "Redis", "test", "primary_control_plane",
                script, "serial", 1, true, List.of(), List.of(), List.of(), "").withVerification(verify);
        for (long jobId : List.of(42L, 7L, 8L)) {
            Path input = Files.createTempFile(temporaryDirectory, "redis-password-", ".secret");
            Files.writeString(input, "test-only-redis-transport");
            when(passwords.createPasswordFile(1L)).thenReturn(input);
            JobService.NodeOutcome outcome = runner(passwords).run(jobId, cluster, List.of(node), node, step);
            assertThat(outcome.success()).isEqualTo(jobId != 7L);
            if (jobId == 8L) assertThat(outcome.status()).isEqualTo("skipped");
            assertThat(input).doesNotExist();
            Path remote = remoteRoot.resolve("tmp/kubefactory/jobs/" + jobId
                    + "/steps/43-install-redis-sentinel/cp-a");
            assertThat(remote.resolve("redis-password")).doesNotExist();
            assertThat(Files.readString(remote.resolve("runtime.env")))
                    .contains("KF_REDIS_PASSWORD_FILE='./redis-password'").doesNotContain("test-only-redis-transport");
            Path evidence = temporaryDirectory.resolve("data/jobs/" + jobId + "/evidence/43-install-redis-sentinel/cp-a");
            try (var paths = Files.walk(evidence)) {
                for (Path file : paths.filter(Files::isRegularFile).toList()) {
                    assertThat(Files.readString(file)).doesNotContain("test-only-redis-transport");
                }
            }
        }
        assertThat(commands).anyMatch(command -> command.startsWith("chmod 0600 -- "));
        assertThat(commands).noneMatch(command -> command.contains("test-only-redis-transport"));
    }

    @Test
    void transfersRegistryAuthenticationPrivatelyAndCleansSuccessFailureSkipAndPermissionFailure() throws Exception {
        ReflectionTestUtils.setField(cluster, "id", 1L);
        RegistryCredentialService credentials = mock(RegistryCredentialService.class);
        RuntimeSettings settings = new RuntimeSettings(Map.of("k8s_home", "/data/k8s_install"), Map.of(),
                Map.of("external_registries", List.of(Map.of("address", "https://private.example:5443",
                        "skip_verify", false, "credential_ref", "15d8ed7f-5ec1-44e0-a187-f175d9bf028a"))));
        Path project = temporaryDirectory.resolve("registry-project");
        Path script = Files.createDirectories(project.resolve("scripts/steps/runtime")).resolve("step.sh");
        Path verify = Files.createDirectories(project.resolve("scripts/verify/runtime")).resolve("verify.sh");
        Files.createDirectories(project.resolve("scripts/lib"));
        Files.writeString(project.resolve("scripts/lib/managed_config.sh"), "# transport fixture\n");
        Files.writeString(script, "#!/bin/bash\nexit 0\n");
        Files.writeString(verify, "#!/bin/bash\nexit 0\n");
        InstallStep step = InstallStep.script("16-install-containerd", "容器运行时", "test", "primary_control_plane",
                script, "serial", 1, true, List.of(), List.of(), List.of(), "").withVerification(verify);
        String encoded = java.util.Base64.getEncoder().encodeToString("robot-user:test-registry-secret".getBytes(StandardCharsets.UTF_8));
        for (long jobId : List.of(42L, 7L, 8L, 9L)) {
            Path secretDirectory = Files.createTempDirectory(temporaryDirectory, "registry-auth-");
            Path input = secretDirectory.resolve("auth");
            Files.writeString(input, "private.example:5443\t" + encoded + "\n");
            when(credentials.createAuthenticationFile(1L, settings.externalRegistries())).thenReturn(input);
            RemoteStepRunner runner = runner();
            runner.registryCredentials(credentials);
            JobService.NodeOutcome outcome = runner.run(jobId, cluster, List.of(node), node, step, settings);
            assertThat(outcome.success()).isEqualTo(jobId == 42L || jobId == 8L);
            if (jobId == 8L) assertThat(outcome.status()).isEqualTo("skipped");
            assertThat(input).doesNotExist();
            assertThat(secretDirectory).doesNotExist();
            Path remote = remoteRoot.resolve("tmp/kubefactory/jobs/" + jobId + "/steps/16-install-containerd/cp-a");
            assertThat(remote.resolve("external-registry-auth")).doesNotExist();
            assertThat(Files.readString(remote.resolve("runtime.env")))
                    .contains("KF_EXTERNAL_REGISTRY_AUTH_FILE=")
                    .doesNotContain("robot-user", "test-registry-secret", encoded, "credential_ref");
            try (var paths = Files.walk(temporaryDirectory.resolve("data/jobs/" + jobId))) {
                for (Path file : paths.filter(Files::isRegularFile).toList()) {
                    assertThat(Files.readString(file)).doesNotContain("robot-user", "test-registry-secret", encoded);
                }
            }
        }
        assertThat(commands).noneMatch(command -> command.contains("robot-user") || command.contains("test-registry-secret") || command.contains(encoded));
    }

    @Test
    void registryAuthenticationExitTrapCleansEvenWhenVerificationFails() throws Exception {
        String bash = availableBash();
        Assumptions.assumeTrue(bash != null);
        Path directory = Files.createDirectory(temporaryDirectory.resolve("registry-wrapper"));
        Path secret = directory.resolve("auth");
        Files.writeString(secret, "private-auth");
        Files.writeString(directory.resolve("runtime.env"), "export KF_EXTERNAL_REGISTRY_AUTH_FILE="
                + RuntimeEnvRenderer.shellQuote(secret.toString().replace('\\', '/')) + "\n");
        Files.writeString(directory.resolve("verify.sh"), "#!/bin/bash\nexit 7\n");
        String command = ReflectionTestUtils.invokeMethod(RemoteStepRunner.class,
                "buildVerificationCommand", directory.toString().replace('\\', '/'));
        assertThat(runBash(bash, "-c", command)).isEqualTo(7);
        assertThat(secret).doesNotExist();
    }

    @Test
    void maintenanceAlwaysExecutesAndOnlyVerifiesAfterward() throws Exception {
        Path script = temporaryDirectory.resolve("maintenance-step.sh");
        Path verify = temporaryDirectory.resolve("maintenance-verify.sh");
        Files.writeString(script, "#!/bin/bash\nexit 0\n", StandardCharsets.UTF_8);
        Files.writeString(verify, "#!/bin/bash\nexit 0\n", StandardCharsets.UTF_8);
        InstallStep step = InstallStep.script(
                "maintenance-test", "维护任务", "maintenance", "primary_control_plane", script,
                "serial", 1, true, List.of(), List.of(), List.of(), "")
                .withVerification(verify)
                .withType(InstallStep.StepType.MAINTENANCE);

        JobService.NodeOutcome outcome = runner().run(42L, cluster, List.of(node), node, step);

        assertThat(outcome.success()).isTrue();
        assertThat(outcome.status()).isEqualTo("success");
        assertThat(outcome.verificationPhase()).isEqualTo("after");
        assertThat(commands.stream().filter(command -> command.contains("bash ./step.sh")).toList()).hasSize(1);
        assertThat(commands.stream().filter(command -> command.contains("bash ./verify.sh")).toList()).hasSize(1);
        int execution = java.util.stream.IntStream.range(0, commands.size())
                .filter(index -> commands.get(index).contains("bash ./step.sh")).findFirst().orElseThrow();
        int verification = java.util.stream.IntStream.range(0, commands.size())
                .filter(index -> commands.get(index).contains("bash ./verify.sh")).findFirst().orElseThrow();
        assertThat(execution).isLessThan(verification);
    }

    @Test
    void recoversRequiredOutputsWhenInitializationIsPreverified() throws Exception {
        Path script = temporaryDirectory.resolve("recover-init-step.sh");
        Path verify = temporaryDirectory.resolve("recover-init-verify.sh");
        Path recovery = temporaryDirectory.resolve("recover-init-outputs.sh");
        Files.writeString(script, "#!/bin/bash\n", StandardCharsets.UTF_8);
        Files.writeString(verify, "#!/bin/bash\nexit 0\n", StandardCharsets.UTF_8);
        Files.writeString(recovery, "#!/bin/bash\nexit 0\n", StandardCharsets.UTF_8);
        InstallStep step = InstallStep.script(
                "recover-init", "恢复 Join 产物", "test", "primary_control_plane", script,
                "serial", 1, true, List.of(), List.of(),
                List.of(new InstallStep.Output("control_join", "/tmp/k8s/kube_join_master"),
                        new InstallStep.Output("worker_join", "/tmp/k8s/kube_join_nodes")), "")
                .withVerificationAndRecovery(verify, recovery);

        JobService.NodeOutcome outcome = runner().run(42L, cluster, List.of(node), node, step);

        assertThat(outcome.status()).isEqualTo("skipped");
        assertThat(commands).anyMatch(command -> command.contains("bash ./recovery.sh"));
        assertThat(commands).noneMatch(command -> command.contains("bash ./step.sh"));
        Path artifacts = temporaryDirectory.resolve("data/jobs/42/artifacts");
        assertThat(artifacts.resolve("control_join")).hasContent("control-command");
        assertThat(artifacts.resolve("worker_join")).hasContent("worker-command");
        Path evidence = temporaryDirectory.resolve("data/jobs/42/evidence/recover-init/cp-a");
        assertThat(evidence.resolve("recovery.properties")).hasContent("exit_code=0\n");
        assertThat(evidence.resolve("outputs/control_join")).hasContent("control-command");
        assertThat(evidence.resolve("outputs/worker_join")).hasContent("worker-command");
    }

    @Test
    void installsOnlyAfterExitTenAndRequiresSuccessfulPostVerification() throws Exception {
        Path script = temporaryDirectory.resolve("strict-install-step.sh");
        Path verify = temporaryDirectory.resolve("strict-install-verify.sh");
        Path resource = temporaryDirectory.resolve("strict-install-resource.tgz");
        Files.writeString(script, "#!/bin/bash\n", StandardCharsets.UTF_8);
        Files.writeString(verify, "#!/bin/bash\nexit 10\n", StandardCharsets.UTF_8);
        Files.writeString(resource, "payload", StandardCharsets.UTF_8);
        InstallStep step = InstallStep.script(
                "strict-install", "严格验证安装", "test", "primary_control_plane", script,
                "serial", 1, true,
                List.of(InstallStep.Resource.local(resource, "file", "/tmp/strict-install.tgz")),
                List.of(), List.of(), "").withVerification(verify);

        JobService.NodeOutcome outcome = runner().run(42L, cluster, List.of(node), node, step);

        assertThat(outcome.success()).isTrue();
        assertThat(outcome.status()).isEqualTo("success");
        assertThat(outcome.verificationPhase()).isEqualTo("after");
        assertThat(commands.stream().filter(command -> command.contains("bash ./verify.sh"))).hasSize(2);
        assertThat(commands.stream().filter(command -> command.contains("bash ./step.sh"))).hasSize(1);
        assertThat(remoteRoot.resolve("tmp/strict-install.tgz")).hasContent("payload");
        Path evidence = temporaryDirectory.resolve("data/jobs/42/evidence/strict-install/cp-a");
        assertThat(evidence.resolve("verification-before.properties"))
                .hasContent("phase=before\nexit_code=10\n");
        assertThat(evidence.resolve("verification-after.properties"))
                .hasContent("phase=after\nexit_code=0\n");
    }

    @Test
    void rejectsVerificationConfigurationErrorWithoutRunningInstall() throws Exception {
        Path script = temporaryDirectory.resolve("strict-error-step.sh");
        Path verify = temporaryDirectory.resolve("strict-error-verify.sh");
        Files.writeString(script, "#!/bin/bash\n", StandardCharsets.UTF_8);
        Files.writeString(verify, "#!/bin/bash\nexit 20\n", StandardCharsets.UTF_8);
        InstallStep step = InstallStep.script(
                "strict-error", "验证配置错误", "test", "primary_control_plane", script,
                "serial", 1, true, List.of(), List.of(), List.of(), "").withVerification(verify);

        JobService.NodeOutcome outcome = runner().run(42L, cluster, List.of(node), node, step);

        assertThat(outcome.success()).isFalse();
        assertThat(outcome.message()).isEqualTo("PREVERIFY_FAILED/CONFIGURATION_ERROR/exit_code=20");
        assertThat(outcome.verificationPhase()).isEqualTo("before");
        assertThat(commands).noneMatch(command -> command.contains("bash ./step.sh"));
    }

    @Test
    void distinguishesVerificationTimeoutAndUnknownExitCodes() throws Exception {
        JobService.NodeOutcome timeout = runner().run(
                42L, cluster, List.of(node), node, strictStep("strict-timeout"));
        JobService.NodeOutcome unknown = runner().run(
                42L, cluster, List.of(node), node, strictStep("strict-unknown"));

        assertThat(timeout.success()).isFalse();
        assertThat(timeout.message()).isEqualTo("PREVERIFY_FAILED/VERIFICATION_TIMEOUT/exit_code=21");
        assertThat(unknown.success()).isFalse();
        assertThat(unknown.message()).isEqualTo("PREVERIFY_FAILED/VERIFICATION_ERROR/exit_code=37");
    }

    @Test
    void failsStepWhenPostVerificationDoesNotPass() throws Exception {
        JobService.NodeOutcome outcome = runner().run(
                42L, cluster, List.of(node), node, strictStep("strict-post-fail"));

        assertThat(outcome.success()).isFalse();
        assertThat(outcome.message()).isEqualTo("POSTVERIFY_FAILED/CONFIGURATION_ERROR/exit_code=20");
        assertThat(outcome.verificationPhase()).isEqualTo("after");
        assertThat(commands.stream().filter(command -> command.contains("bash ./step.sh"))).hasSize(1);
    }

    @Test
    void ordersRuntimeScriptSafeArgumentsAndVerifyWithoutExecutingTheUploadedScript() throws Exception {
        Path script = temporaryDirectory.resolve("syntax-only-step.sh");
        Files.writeString(script, "#!/bin/bash\nexit 47\n", StandardCharsets.UTF_8);
        String maliciousArgument = "value'; touch /tmp/kubefactory-command-injection; #";
        InstallStep step = InstallStep.script(
                "syntax-only", "命令链", "test", "primary_control_plane", script,
                "serial", 1, true, List.of(),
                List.of(new InstallStep.Argument(maliciousArgument, null)), List.of(),
                "test {node_hostname} = {node_hostname}");

        JobService.NodeOutcome outcome = runner().run(42L, cluster, List.of(node), node, step);

        assertThat(outcome.success()).isTrue();
        String command = unquoteBashLoginCommand(commands.get(commands.size() - 1));
        assertThat(command)
                .containsSubsequence(
                        "source ./runtime.env",
                        "bash ./step.sh 'value'\"'\"'; touch /tmp/kubefactory-command-injection; #'",
                        "test 'cp-a' = 'cp-a'");
        assertThat(command).doesNotContain("bash ./step.sh value'; touch");

        Path compatibilityDirectory = Files.createDirectory(temporaryDirectory.resolve("bash-compatibility"));
        Path runtime = compatibilityDirectory.resolve("runtime.env");
        Path uploadedScript = compatibilityDirectory.resolve("step.sh");
        Files.copy(remoteRoot.resolve("tmp/kubefactory/jobs/42/steps/syntax-only/cp-a/runtime.env"), runtime);
        Files.copy(remoteRoot.resolve("tmp/kubefactory/jobs/42/steps/syntax-only/cp-a/step.sh"), uploadedScript);
        String bash = availableBash();
        Assumptions.assumeTrue(bash != null, "当前环境未提供 Bash，跳过语法兼容检查");
        assertThat(runBash(bash, "-n", runtime.toString())).isZero();
        assertThat(runBash(bash, "-n", uploadedScript.toString())).isZero();
        assertThat(runBash(bash, "-c", "set -e; source \"$1\"", "bash", runtime.toString())).isZero();
    }

    @Test
    void returnsStableFailureSummaryAndExitCode() throws Exception {
        Path script = temporaryDirectory.resolve("fail-step.sh");
        Files.writeString(script, "#!/bin/bash\nexit 7\n", StandardCharsets.UTF_8);
        InstallStep step = InstallStep.script(
                "fail-step", "失败步骤", "test", "primary_control_plane", script,
                "serial", 1, true, List.of(), List.of(), List.of(), "");

        JobService.NodeOutcome outcome = runner().run(
                7L, cluster, List.of(node), node, step);

        assertThat(outcome.success()).isFalse();
        assertThat(outcome.exitCode()).isEqualTo(7);
        assertThat(outcome.message()).isEqualTo("执行失败，退出码: 7");
        assertThat(Path.of(outcome.logPath())).hasContent("failed\n");
        Path evidence = temporaryDirectory.resolve("data/jobs/7/evidence/fail-step/cp-a");
        assertThat(Files.readString(evidence.resolve("result.properties")))
                .contains("success=false", "exit_code=7");
        assertThat(evidence.resolve("execution.log")).hasContent("failed\n");
    }

    @Test
    void retainsCommandLogResultAndChecksumEvidence() throws Exception {
        RemoteStepRunner.CommandOutcome outcome = runner().runCommandCapture(
                9L, cluster, node, "inspect-state", "printf state", Duration.ofSeconds(10));

        assertThat(outcome.exitCode()).isZero();
        Path evidence = temporaryDirectory.resolve("data/jobs/9/evidence/inspect-state/cp-a");
        assertThat(evidence.resolve("command.sh")).hasContent("#!/bin/bash\nprintf state\n");
        assertThat(evidence.resolve("execution.log")).hasContent("stdout\nstderr\n");
        assertThat(Files.readString(evidence.resolve("result.properties")))
                .contains("success=true", "exit_code=0");
        assertThat(Files.readString(evidence.resolve("checksums.sha256")))
                .contains("command.sh", "execution.log", "result.properties");
    }

    @Test
    void persistsAndPublishesRedactedProgressBeforeExitWithoutFinalOverwrite() throws Exception {
        JobService jobs = mock(JobService.class);
        EventService events = mock(EventService.class);
        JobStep metadata = mock(JobStep.class);
        when(jobs.listSteps(9L)).thenReturn(List.of(metadata));
        when(metadata.getId()).thenReturn(12L);
        when(metadata.getStepKey()).thenReturn("live-output");
        when(metadata.getName()).thenReturn("探测");
        ReflectionTestUtils.setField(node, "id", 30L);
        var progress = new java.util.concurrent.CountDownLatch(1);
        List<JobLogService.LogEntry> records = new CopyOnWriteArrayList<>();
        doAnswer(call -> {
            Map<String, Object> payload = call.getArgument(1);
            @SuppressWarnings("unchecked") List<JobLogService.LogEntry> batch =
                    (List<JobLogService.LogEntry>) payload.get("entries");
            records.addAll(batch);
            progress.countDown();
            return null;
        }).when(events).publishLog(eq(9L), anyMap());
        JobLogService logs = new JobLogService(jobs, temporaryDirectory.resolve("data").toString(), events);
        RemoteStepRunner runner = runner();
        ReflectionTestUtils.setField(runner, "jobLogs", logs);
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var future = executor.submit(() -> runner.runCommandCapture(9, cluster, node,
                    "live-output", "printf live-output", Duration.ofSeconds(5)));
            assertThat(progress.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(future.isDone()).isFalse();
            Path path = temporaryDirectory.resolve("data/jobs/9/logs/live-output/cp-a.log");
            assertThat(Files.readString(path)).contains("中文进度\n").doesNotContain("hidden-value");
            releaseLive.countDown();
            assertThat(future.get(3, java.util.concurrent.TimeUnit.SECONDS).exitCode()).isZero();
            assertThat(Files.readString(path)).isEqualTo("中文进度\npassword=[REDACTED]\n错误尾部\n");
            assertThat(records).extracting(JobLogService.LogEntry::message)
                    .containsExactly("中文进度", "password=[REDACTED]", "错误尾部");
            assertThat(records).allMatch(record -> record.stepId() == 12 && record.nodeId() == 30);
            assertThat(records).extracting(JobLogService.LogEntry::id).doesNotHaveDuplicates();
        } finally { releaseLive.countDown(); executor.shutdownNow(); logs.close(); }
    }

    @Test
    void timeoutKeepsProgressAndFinalUnterminatedStderrInExecutionEvidence() throws Exception {
        try {
            var result = runner().runCommandCapture(9, cluster, node, "live-output",
                    "printf live-output", Duration.ofMillis(400));
            assertThat(result.exitCode()).isNotZero();
            assertThat(Files.readString(Path.of(result.logPath())))
                    .contains("中文进度\n", "password=[REDACTED]\n", "错误尾部\n", "超时")
                    .doesNotContain("hidden-value");
            assertThat(Files.readString(temporaryDirectory.resolve("data/jobs/9/evidence/live-output/cp-a/execution.log")))
                    .isEqualTo(Files.readString(Path.of(result.logPath())));
        } finally { releaseLive.countDown(); }
    }

    @Test
    void uploadsDirectoryResourceTreeAndThenExecutesStep() throws Exception {
        Path directory = Files.createDirectory(temporaryDirectory.resolve("payload"));
        Files.createDirectories(directory.resolve("bin/tools"));
        Files.writeString(directory.resolve("bin/tools/containerd"), "binary", StandardCharsets.UTF_8);
        Files.writeString(directory.resolve("tenant.env"), "plain-text-secret", StandardCharsets.UTF_8);
        Path script = temporaryDirectory.resolve("directory-step.sh");
        Files.writeString(script, "#!/bin/bash\n", StandardCharsets.UTF_8);
        InstallStep step = InstallStep.script(
                "directory-step", "目录资源", "test", "primary_control_plane", script,
                "serial", 1, true,
                List.of(InstallStep.Resource.local(directory, "directory",
                        "/tmp/kubefactory/jobs/{job_id}/resources/shared")),
                List.of(), List.of(), "");

        JobService.NodeOutcome outcome = runner().run(
                8L, cluster, List.of(node), node, step,
                new RemoteStepRunner.RuntimePaths());

        assertThat(outcome.success()).isTrue();
        assertThat(remoteRoot.resolve("tmp/kubefactory/jobs/8/resources/shared/bin/tools/containerd"))
                .hasContent("binary");
        assertThat(remoteRoot.resolve("tmp/kubefactory/jobs/8/resources/shared/tenant.env"))
                .hasContent("plain-text-secret");
        assertThat(commands).noneMatch(command -> command.contains("rm -rf --"));
        Path evidence = temporaryDirectory.resolve(
                "data/jobs/8/evidence/directory-step/cp-a/resources/01-payload");
        assertThat(evidence.resolve("bin/tools/containerd")).hasContent("binary");
        assertThat(evidence.resolve("tenant.env")).hasContent("plain-text-secret");
    }

    @Test
    void legacyResourceNamespaceIsMappedOnlyForTheCurrentJobAndUploadedWhereRuntimePoints() throws Exception {
        Path directory = Files.createDirectory(temporaryDirectory.resolve("legacy-payload"));
        Files.writeString(directory.resolve("payload"), "historical-resource");
        Path script = temporaryDirectory.resolve("legacy-step.sh");
        Files.writeString(script, "#!/bin/bash\n");
        InstallStep step = InstallStep.script("legacy-step", "旧资源", "test", "primary_control_plane", script,
                "serial", 1, true, List.of(InstallStep.Resource.local(directory, "directory",
                        "/tmp/kubefoundry/jobs/{job_id}/resources/shared")), List.of(), List.of(), "");
        assertThat(runner().run(8L, cluster, List.of(node), node, step).success()).isTrue();
        assertThat(remoteRoot.resolve("tmp/kubefactory/jobs/8/resources/shared/payload")).hasContent("historical-resource");
        assertThat(remoteRoot.resolve("tmp/kubefactory/jobs/8/steps/legacy-step/cp-a/runtime.env"))
                .content().contains("KF_COMPONENT_RESOURCE_DIR='/tmp/kubefactory/jobs/8/resources/shared'");
        assertThat(Files.exists(remoteRoot.resolve("tmp/kubefoundry/jobs/8"))).isFalse();
        assertThat(RemoteStepRunner.compatibleResourcePath("/tmp/kubefoundry/jobs/9/resources/shared", 8))
                .isEqualTo("/tmp/kubefoundry/jobs/9/resources/shared");
        assertThat(RemoteStepRunner.compatibleResourcePath("/user/tmp/kubefoundry/jobs/8/resources/shared", 8))
                .isEqualTo("/user/tmp/kubefoundry/jobs/8/resources/shared");
        assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> RemoteStepRunner.compatibleResourcePath(
                "/tmp/kubefoundry/jobs/8/resources/../outside", 8))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void usesTheSamePrimaryControlPlaneByIdForArgumentsAndVerifyPlaceholders() throws Exception {
        ReflectionTestUtils.setField(node, "id", 20L);
        node.update("a-control", null, null, null, null, null);
        Node primary = RuntimeEnvRendererTest.node(
                cluster, "z-control", "10.0.0.10", "control_plane", "amd64");
        ReflectionTestUtils.setField(primary, "id", 10L);
        Path script = temporaryDirectory.resolve("primary.sh");
        Files.writeString(script, "#!/bin/bash\n", StandardCharsets.UTF_8);
        InstallStep step = InstallStep.script("primary", "主控参数", "test", "control_plane", script,
                "serial", 1, true, List.of(),
                List.of(new InstallStep.Argument(null, "primary_control_ip")), List.of(),
                "test {primary_control_ip} = {primary_control_ip}");

        JobService.NodeOutcome outcome = runner().run(42L, cluster, List.of(node, primary), node, step);

        assertThat(outcome.success()).isTrue();
        assertThat(commands.get(commands.size() - 1)).contains("10.0.0.10").doesNotContain("10.0.0.20");
    }

    @Test
    void normalizesDuplicateIpsForRuntimeArgumentsAndVerifyPlaceholders() throws Exception {
        ReflectionTestUtils.setField(node, "id", 10L);
        node.update("worker-a", null, null, "worker", null, null);
        Node duplicateControl = RuntimeEnvRendererTest.node(
                cluster, "duplicate-control", "127.0.0.1", "control_plane", "amd64");
        Node canonicalControl = RuntimeEnvRendererTest.node(
                cluster, "cp-primary", "10.0.0.30", "control_plane", "amd64");
        ReflectionTestUtils.setField(duplicateControl, "id", 20L);
        ReflectionTestUtils.setField(canonicalControl, "id", 30L);
        Path script = temporaryDirectory.resolve("normalized-primary.sh");
        Files.writeString(script, "#!/bin/bash\n", StandardCharsets.UTF_8);
        InstallStep step = InstallStep.script(
                "normalized-primary", "规范化主控", "test", "all_nodes", script,
                "serial", 1, true, List.of(),
                List.of(new InstallStep.Argument(null, "primary_control_ip")), List.of(),
                "test {primary_control_hostname} = {primary_control_hostname}");

        JobService.NodeOutcome outcome = runner().run(42L, cluster,
                List.of(duplicateControl, canonicalControl, node), node, step);

        assertThat(outcome.success()).isTrue();
        assertThat(commands.get(commands.size() - 1))
                .contains("10.0.0.30", "cp-primary")
                .doesNotContain("duplicate-control");
        assertThat(Files.readString(remoteRoot.resolve(
                "tmp/kubefactory/jobs/42/steps/normalized-primary/worker-a/runtime.env")))
                .contains("export KF_PRIMARY_CONTROL_IP='10.0.0.30'");
    }

    @Test
    void retriesTransientClusterHealthFailuresWithoutWaitingInTests() {
        AtomicInteger attempts = new AtomicInteger();
        RemoteStepRunner runner = healthRunner(attempts, List.of(
                new RemoteStepRunner.CommandOutcome(1, "", "temporary", "health.log"),
                healthyHealthOutput()));
        InstallStep step = InstallStep.builtin("health", "健康", "verify", "primary_control_plane",
                "cluster_health", "serial", 1, true, "");

        JobService.NodeOutcome outcome = runner.run(1L, cluster, List.of(node), node, step);

        assertThat(outcome.success()).isTrue();
        assertThat(attempts).hasValue(2);
    }

    @Test
    void failsClusterHealthAfterTheConfiguredFinalAttempt() {
        AtomicInteger attempts = new AtomicInteger();
        RemoteStepRunner runner = healthRunner(attempts, List.of(
                new RemoteStepRunner.CommandOutcome(0,
                        "cp-a NotReady\n__KF_PODS__\nkube-flannel flannel 0/1 Pending\n", "", "health.log")));
        InstallStep step = InstallStep.builtin("health", "健康", "verify", "primary_control_plane",
                "cluster_health", "serial", 1, true, "");

        JobService.NodeOutcome outcome = runner.run(1L, cluster, List.of(node), node, step);

        assertThat(outcome.success()).isFalse();
        assertThat(attempts).hasValue(3);
    }

    @Test
    void writesRegistryAliasForExternalRegistryWithSafelyQuotedHostsLines() throws Exception {
        cluster.update(null, null, null, null, null,
                "registry'; touch /tmp/pwn; #", "10.0.0.9", null, null);
        InstallStep step = InstallStep.builtin("hostname", "主机名", "k8s_base", "all_nodes",
                "setup_hostname", "serial", 1, true, "");

        JobService.NodeOutcome outcome = runner().run(42L, cluster, List.of(node), node, step);

        assertThat(outcome.success()).isTrue();
        String script = Files.readString(remoteRoot.resolve(
                "tmp/kubefactory/jobs/42/steps/hostname/cp-a/step.sh"));
        assertThat(script).contains("registry'\"'\"'; touch /tmp/pwn; #");
        assertThat(script).contains("printf '%s\\n'");
        assertThat(script).contains("source ./managed_config.sh");
        assertThat(script).contains("kf_replace_managed_block /etc/hosts");
        assertThat(script).doesNotContain("cat >> /etc/hosts <<");
    }

    @Test
    void copiesManagedConfigurationLibraryForOwningInstallSteps() throws Exception {
        Path projectRoot = BaseInstallPlanFactory.discoverProjectRoot(Path.of("").toAbsolutePath());
        InstallStep step = new BaseInstallPlanFactory(projectRoot).create().steps().stream()
                .filter(candidate -> candidate.key().equals("15-environment-config"))
                .findFirst().orElseThrow();
        Path target = temporaryDirectory.resolve("managed_config.sh");

        ReflectionTestUtils.invokeMethod(RemoteStepRunner.class,
                "writeManagedConfigLibrary", target, step);

        assertThat(target).isRegularFile();
        assertThat(Files.readString(target)).contains("kf_install_replacement")
                .contains("kf_replace_managed_block");
    }

    @Test
    void writesNodeAndRegistryNamesWhenTheyShareTheSameIp() throws Exception {
        cluster.update(null, null, null, null, null, "registry-alias", "127.0.0.1", null, null);
        node.replaceRoles(List.of("control_plane", "registry"));
        InstallStep step = InstallStep.builtin("hostname", "主机名", "k8s_base", "all_nodes",
                "setup_hostname", "serial", 1, true, "");

        JobService.NodeOutcome outcome = runner().run(42L, cluster, List.of(node), node, step);

        assertThat(outcome.success()).isTrue();
        assertThat(Files.readString(remoteRoot.resolve(
                "tmp/kubefactory/jobs/42/steps/hostname/cp-a/step.sh")))
                .contains("'127.0.0.1    cp-a registry'");
    }

    @Test
    void usesRuntimeRegistryFallbackForHostsAliasWhenHostnameIsBlank() throws Exception {
        cluster.update(null, null, null, null, null, "   ", "127.0.0.1", null, null);
        InstallStep step = InstallStep.builtin("hostname", "主机名", "k8s_base", "all_nodes",
                "setup_hostname", "serial", 1, true, "");

        JobService.NodeOutcome outcome = runner().run(42L, cluster, List.of(node), node, step);

        assertThat(outcome.success()).isTrue();
        assertThat(Files.readString(remoteRoot.resolve(
                "tmp/kubefactory/jobs/42/steps/hostname/cp-a/step.sh")))
                .contains("'127.0.0.1    cp-a registry'");
        assertThat(Files.readString(remoteRoot.resolve(
                "tmp/kubefactory/jobs/42/steps/hostname/cp-a/runtime.env")))
                .contains("export KF_REGISTRY_HOSTNAME='registry'");
    }

    private RemoteStepRunner healthRunner(
            AtomicInteger attempts, List<RemoteStepRunner.CommandOutcome> outcomes) {
        return new RemoteStepRunner(null, null, new RuntimeEnvRenderer(), temporaryDirectory.resolve("data"),
                new RemoteStepRunner.ClusterHealthRetryPolicy(3, Duration.ofSeconds(10), duration -> { })) {
            @Override
            public CommandOutcome runCommandCapture(
                    long jobId, Cluster targetCluster, Node target, String stepKey, String command,
                    Duration timeout) {
                int index = attempts.getAndIncrement();
                return outcomes.get(Math.min(index, outcomes.size() - 1));
            }
        };
    }

    private static RemoteStepRunner.CommandOutcome healthyHealthOutput() {
        return new RemoteStepRunner.CommandOutcome(0,
                "cp-a Ready\n__KF_PODS__\nkube-flannel flannel 1/1 Running\n", "", "health.log");
    }

    private RemoteStepRunner runner() {
        return runner(null);
    }

    private RemoteStepRunner runner(RedisPasswordService passwords) {
        return new RemoteStepRunner(
                new SshService(),
                (targetCluster, target, work) -> {
                    SshConnectionSpec spec = new SshConnectionSpec(
                            target.getIp(), target.getSshPort(), target.getSshUser(),
                            Duration.ofSeconds(3), Duration.ofSeconds(3));
                    try (SshSession session = clients.connectWithKey(spec, clientKey)) {
                        return work.apply(session);
                    }
                },
                new RuntimeEnvRenderer(),
                temporaryDirectory.resolve("data"), RemoteStepRunner.ClusterHealthRetryPolicy.defaults(), null, passwords);
    }

    private InstallStep strictStep(String key) throws IOException {
        Path script = temporaryDirectory.resolve(key + "-step.sh");
        Path verify = temporaryDirectory.resolve(key + "-verify.sh");
        Files.writeString(script, "#!/bin/bash\n", StandardCharsets.UTF_8);
        Files.writeString(verify, "#!/bin/bash\n", StandardCharsets.UTF_8);
        return InstallStep.script(key, key, "test", "primary_control_plane", script,
                "serial", 1, true, List.of(), List.of(), List.of(), "")
                .withVerification(verify);
    }

    private static String availableBash() {
        List<String> candidates = System.getProperty("os.name").startsWith("Windows")
                ? List.of("C:/Program Files/Git/bin/bash.exe", "bash")
                : List.of("bash");
        for (String candidate : candidates) {
            try {
                if (new ProcessBuilder(candidate, "--version").start().waitFor() == 0) return candidate;
            } catch (IOException | InterruptedException exception) {
                if (exception instanceof InterruptedException) Thread.currentThread().interrupt();
            }
        }
        return null;
    }

    private static int runBash(String bash, String... arguments) throws Exception {
        String[] command = new String[arguments.length + 1];
        command[0] = bash;
        System.arraycopy(arguments, 0, command, 1, arguments.length);
        return new ProcessBuilder(command).start().waitFor();
    }

    private static String unquoteBashLoginCommand(String command) {
        assertThat(command).startsWith("bash -lc '").endsWith("'");
        return command.substring("bash -lc '".length(), command.length() - 1)
                .replace("'\"'\"'", "'");
    }

    private final class TestCommand extends AbstractCommandSupport {
        private TestCommand(String command) {
            super(command, null);
        }

        @Override
        public void run() {
            commands.add(getCommand());
            try {
                if (getCommand().contains("printf live-output")) {
                    getOutputStream().write("中文进度\npass".getBytes(StandardCharsets.UTF_8));
                    getOutputStream().flush();
                    Thread.sleep(30);
                    getOutputStream().write("word=hidden-value\n".getBytes(StandardCharsets.UTF_8));
                    getOutputStream().flush();
                    getErrorStream().write("错误尾部".getBytes(StandardCharsets.UTF_8));
                    getErrorStream().flush();
                    releaseLive.await(3, java.util.concurrent.TimeUnit.SECONDS);
                    onExit(0);
                } else if (getCommand().contains("mkdir -p")) {
                    Files.createDirectories(remoteRoot.resolve("tmp/kubefactory/")
                            .resolve(getCommand().contains("/42/") ? "42" :
                                    getCommand().contains("/7/") ? "7" : "8"));
                    onExit(0);
                } else if (getCommand().startsWith("rm -f -- '/tmp/kubefactory/jobs/")
                        && (getCommand().endsWith("/redis-password'") || getCommand().endsWith("/external-registry-auth'"))) {
                    String target = getCommand().substring("rm -f -- '".length(), getCommand().length() - 1);
                    Path file = remoteRoot.resolve(target.substring(1)).normalize();
                    if (!file.startsWith(remoteRoot)) throw new IOException("清理路径越界");
                    Files.deleteIfExists(file);
                    onExit(0);
                } else if (getCommand().startsWith("chmod 0600 -- ") && getCommand().contains("/9/")
                        && getCommand().contains("external-registry-auth")) {
                    onExit(7);
                } else if (getCommand().contains("/16-install-containerd/")
                        && (getCommand().contains("bash ./verify.sh") || getCommand().contains("bash ./step.sh"))) {
                    String id = getCommand().contains("/42/") ? "42" : getCommand().contains("/7/") ? "7" : "8";
                    Path file = remoteRoot.resolve("tmp/kubefactory/jobs/" + id + "/steps/16-install-containerd/cp-a/external-registry-auth");
                    if (!Files.readString(file).startsWith("private.example:5443\t")) throw new IOException("认证文件未传递");
                    getOutputStream().write(("robot-user test-registry-secret " + Files.readString(file) + "\n").getBytes(StandardCharsets.UTF_8));
                    getOutputStream().flush();
                    if (getCommand().contains("bash ./verify.sh")) {
                        int attempt = verificationCalls.computeIfAbsent("registry-" + id, ignored -> new AtomicInteger()).getAndIncrement();
                        onExit(id.equals("8") || attempt > 0 ? 0 : 10);
                    } else onExit(id.equals("7") ? 7 : 0);
                } else if (getCommand().contains("/43-install-redis-sentinel/")
                        && (getCommand().contains("bash ./verify.sh") || getCommand().contains("bash ./step.sh"))) {
                    String id = getCommand().contains("/42/") ? "42" : getCommand().contains("/7/") ? "7" : "8";
                    Path file = remoteRoot.resolve("tmp/kubefactory/jobs/" + id
                            + "/steps/43-install-redis-sentinel/cp-a/redis-password");
                    if (!Files.readString(file).equals("test-only-redis-transport")) throw new IOException("密码未传递");
                    if (getCommand().contains("bash ./verify.sh")) {
                        int attempt = verificationCalls.computeIfAbsent("redis-" + id,
                                ignored -> new AtomicInteger()).getAndIncrement();
                        onExit(id.equals("8") || attempt > 0 ? 0 : 10);
                    } else onExit(id.equals("7") ? 7 : 0);
                } else if (getCommand().contains("/strict-install/")
                        && getCommand().contains("bash ./verify.sh")) {
                    int attempt = verificationCalls.computeIfAbsent(
                            "strict-install", ignored -> new AtomicInteger()).getAndIncrement();
                    onExit(attempt == 0 ? 10 : 0);
                } else if (getCommand().contains("/strict-error/")
                        && getCommand().contains("bash ./verify.sh")) {
                    onExit(20);
                } else if (getCommand().contains("/strict-timeout/")
                        && getCommand().contains("bash ./verify.sh")) {
                    onExit(21);
                } else if (getCommand().contains("/strict-unknown/")
                        && getCommand().contains("bash ./verify.sh")) {
                    onExit(37);
                } else if (getCommand().contains("/strict-post-fail/")
                        && getCommand().contains("bash ./verify.sh")) {
                    int attempt = verificationCalls.computeIfAbsent(
                            "strict-post-fail", ignored -> new AtomicInteger()).getAndIncrement();
                    onExit(attempt == 0 ? 10 : 20);
                } else if (getCommand().contains("/recover-init/")
                        && getCommand().contains("bash ./recovery.sh")) {
                    Path outputDirectory = remoteRoot.resolve("tmp/k8s");
                    Files.createDirectories(outputDirectory);
                    Files.writeString(outputDirectory.resolve("kube_join_master"),
                            "control-command\n", StandardCharsets.UTF_8);
                    Files.writeString(outputDirectory.resolve("kube_join_nodes"),
                            "worker-command\n", StandardCharsets.UTF_8);
                    onExit(0);
                } else if (getCommand().contains("/tmp/kubefactory/jobs/7/steps/")
                        && getCommand().contains("bash ./step.sh")) {
                    getErrorStream().write("failed\n".getBytes(StandardCharsets.UTF_8));
                    getErrorStream().flush();
                    onExit(7);
                } else {
                    getOutputStream().write("stdout\n".getBytes(StandardCharsets.UTF_8));
                    getErrorStream().write("stderr\n".getBytes(StandardCharsets.UTF_8));
                    getOutputStream().flush();
                    getErrorStream().flush();
                    onExit(0);
                }
            } catch (IOException exception) {
                onExit(1, exception.getMessage());
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                onExit(1, "interrupted");
            }
        }
    }
}
