package io.kubefactory.installer;

import io.kubefactory.cluster.Cluster;
import io.kubefactory.cluster.ClusterComponentState;
import io.kubefactory.cluster.ClusterComponentStateRepository;
import io.kubefactory.job.Job;
import io.kubefactory.job.JobStep;
import io.kubefactory.job.JobStepRepository;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.ArgumentMatchers.any;

class ComponentInstallationStateServiceTest {

    @Test
    void preverifiedStepsKeepTheComponentInstalledWhenAResumeCompletes() {
        Fixture fixture = fixture("PREVERIFY_SATISFIED");

        fixture.service().complete(fixture.job(), true);

        assertThat(fixture.state().getStatus()).isEqualTo(ClusterComponentState.INSTALLED);
        assertThat(fixture.state().getLastErrorCode()).isNull();
    }

    @Test
    void anUnrelatedSkippedStepDoesNotMarkTheComponentInstalled() {
        Fixture fixture = fixture("COMPONENT_GROUP_PREVIOUS_STEP_FAILED");

        fixture.service().complete(fixture.job(), true);

        assertThat(fixture.state().getStatus()).isEqualTo(ClusterComponentState.FAILED);
        assertThat(fixture.state().getLastErrorCode()).isEqualTo("COMPONENT_STATE_INCOMPLETE");
    }

    @Test
    void aSuccessfulUninstallResetsInstallationStateAndKeepsItsOwningJob() {
        Fixture fixture = operation("component_uninstall");
        fixture.step().markSuccess();

        fixture.service().complete(fixture.job(), true);

        assertThat(fixture.state().getStatus()).isEqualTo(ClusterComponentState.NOT_INSTALLED);
        assertThat(fixture.state().getLastJobId()).isEqualTo(7L);
        assertThat(fixture.state().getInstalledVersion()).isNull();
    }

    @Test
    void aSuccessfulReinstallMarksTheGroupInstalled() {
        Fixture fixture = operation("component_reinstall");
        fixture.step().markSuccess();

        fixture.service().onStepSucceeded(fixture.job(), "nfs");

        assertThat(fixture.state().getStatus()).isEqualTo(ClusterComponentState.INSTALLED);
        assertThat(fixture.state().getLastJobId()).isEqualTo(7L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"component_uninstall", "component_reinstall"})
    void admissionSelectsTheOperationState(String type) {
        Fixture fixture = operation(type);
        fixture.state().markInstalled("1.0", 3L);

        fixture.service().markAccepted(fixture.job(), java.util.Set.of("nfs"));

        assertThat(fixture.state().getStatus()).isEqualTo("component_uninstall".equals(type)
                ? ClusterComponentState.UNINSTALLING : ClusterComponentState.REINSTALLING);
        assertThat(fixture.state().getLastJobId()).isEqualTo(7L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"component_uninstall", "component_reinstall"})
    void aReadinessFailureRestoresTheExactStateWhenTheGroupNeverStarted(String type) {
        Fixture fixture = operation(type);
        fixture.state().markFailed("ORIGINAL_FAILURE", 3L);
        fixture.service().markAccepted(fixture.job(), java.util.Set.of("nfs"));
        fixture.step().markSkipped("JOB_ABORTED");

        fixture.service().complete(fixture.job(), false);

        assertThat(fixture.state().getStatus()).isEqualTo(ClusterComponentState.FAILED);
        assertThat(fixture.state().getLastJobId()).isEqualTo(3L);
        assertThat(fixture.state().getLastErrorCode()).isEqualTo("ORIGINAL_FAILURE");
        assertThat(fixture.state().getInstalledVersion()).isEqualTo("1.0");
    }

    @Test
    void interruptedPendingUninstallRestoresThePreviouslyInstalledState() {
        Fixture fixture = operation("component_uninstall");

        fixture.service().recoverInterrupted(fixture.job());

        assertThat(fixture.state().getStatus()).isEqualTo(ClusterComponentState.INSTALLED);
        assertThat(fixture.state().getLastJobId()).isEqualTo(3L);
        assertThat(fixture.state().getInstalledVersion()).isEqualTo("1.0");
    }

    @Test
    void executorRejectionRestoresThePreviouslyInstalledState() {
        Fixture fixture = operation("component_reinstall");

        fixture.service().markNotStarted(fixture.job());

        assertThat(fixture.state().getStatus()).isEqualTo(ClusterComponentState.INSTALLED);
        assertThat(fixture.state().getLastJobId()).isEqualTo(3L);
    }

    @Test
    void interruptionAfterAGroupStartedReportsTheCorrectOperationFailure() {
        Fixture fixture = operation("component_reinstall");
        fixture.step().markRunning();

        fixture.service().recoverInterrupted(fixture.job());

        assertThat(fixture.state().getStatus()).isEqualTo(ClusterComponentState.FAILED);
        assertThat(fixture.state().getLastErrorCode()).isEqualTo("COMPONENT_REINSTALL_INTERRUPTED");
        assertThat(fixture.state().getLastJobId()).isEqualTo(7L);
    }

    @Test
    void delayedCallbacksCannotOverwriteANewerOwningJob() {
        Fixture fixture = operation("component_uninstall");
        fixture.state().markRunning(ClusterComponentState.REINSTALLING, 8L);
        fixture.step().markSuccess();

        fixture.service().onStepSucceeded(fixture.job(), "nfs");
        fixture.service().complete(fixture.job(), true);
        fixture.service().recoverInterrupted(fixture.job());
        fixture.service().markNotStarted(fixture.job());

        assertThat(fixture.state().getStatus()).isEqualTo(ClusterComponentState.REINSTALLING);
        assertThat(fixture.state().getLastJobId()).isEqualTo(8L);
        verify(fixture.states(), never()).save(any());
    }

    @Test
    void interruptionDoesNotUndoACompletedResumeWithSatisfiedSkippedSteps() {
        Fixture fixture = fixture("RESUME_SOURCE_SUCCEEDED");

        fixture.service().recoverInterrupted(fixture.job());

        assertThat(fixture.state().getStatus()).isEqualTo(ClusterComponentState.INSTALLED);
    }

    @Test
    void mixedDeploymentInfersEachGroupsActionAndRestoresUnstartedGroups() {
        Cluster cluster = mock(Cluster.class);
        when(cluster.getId()).thenReturn(1L);
        Job job = mock(Job.class);
        when(job.getId()).thenReturn(9L);
        when(job.getType()).thenReturn("component_deploy");
        when(job.getCluster()).thenReturn(cluster);
        var states = mock(ClusterComponentStateRepository.class);
        var steps = mock(JobStepRepository.class);
        var service = new ComponentInstallationStateService(states, steps);
        var nfs = new ClusterComponentState(cluster, "nfs");
        nfs.markInstalled("1", 3L);
        var prometheus = new ClusterComponentState(cluster, "prometheus");
        prometheus.markInstalled("1", 3L);
        var traefik = new ClusterComponentState(cluster, "traefik");
        when(states.findByClusterIdAndComponentKey(1L, "nfs")).thenReturn(Optional.of(nfs));
        when(states.findByClusterIdAndComponentKey(1L, "prometheus")).thenReturn(Optional.of(prometheus));
        when(states.findByClusterIdAndComponentKey(1L, "traefik")).thenReturn(Optional.of(traefik));
        var removeNfs = new JobStep(job, "卸载", 1, "nfs", "uninstall-component-nfs", "component_test", "组件测试", 1, 1);
        var removePrometheus = new JobStep(job, "卸载", 2, "prometheus", "uninstall-component-prometheus", "component_test", "组件测试", 1, 1);
        var installPrometheus = new JobStep(job, "安装", 3, "prometheus", "install-prometheus", "component_test", "组件测试", 1, 1);
        var installTraefik = new JobStep(job, "安装", 4, "traefik", "install-traefik", "component_test", "组件测试", 1, 1);
        when(steps.findByJobIdOrderByOrder(9L)).thenReturn(List.of(removeNfs, removePrometheus, installPrometheus, installTraefik));
        service.markAccepted(job, java.util.Set.of("nfs", "prometheus", "traefik"));
        assertThat(nfs.getStatus()).isEqualTo("uninstalling");
        assertThat(prometheus.getStatus()).isEqualTo("reinstalling");
        assertThat(traefik.getStatus()).isEqualTo("installing");
        removeNfs.markSuccess();
        removePrometheus.markSuccess();
        installPrometheus.markRunning();
        service.recoverInterrupted(job);
        assertThat(nfs.getStatus()).isEqualTo("not_installed");
        assertThat(prometheus.getLastErrorCode()).isEqualTo("COMPONENT_REINSTALL_INTERRUPTED");
        assertThat(traefik.getStatus()).isEqualTo("not_installed");
        assertThat(traefik.getLastJobId()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"complete", "recoverInterrupted", "markNotStarted"})
    void unstartedBatchReinstallRemainsFailedUntilTheSavedConfigurationIsDeployed(String entry) {
        for (String action : List.of("install", "uninstall", "reinstall", "legacy_reinstall")) {
            Cluster cluster = mock(Cluster.class);
            when(cluster.getId()).thenReturn(1L);
            Job job = mock(Job.class);
            when(job.getId()).thenReturn(9L);
            when(job.getCluster()).thenReturn(cluster);
            when(job.getType()).thenReturn("legacy_reinstall".equals(action) ? "component_reinstall" : "component_deploy");
            var state = new ClusterComponentState(cluster, "nfs");
            if (!"install".equals(action)) state.markInstalled("previous-version", 3L);
            var repository = mock(ClusterComponentStateRepository.class);
            when(repository.findByClusterIdAndComponentKey(1L, "nfs")).thenReturn(Optional.of(state));
            var stepRepository = mock(JobStepRepository.class);
            var remove = new JobStep(job, "卸载", 1, "nfs", "uninstall-component-nfs", "removal", "卸载组件", 1, 1);
            var install = new JobStep(job, "安装", 2, "nfs", "install-nfs", "installation", "安装组件", 2, 1);
            when(stepRepository.findByJobIdOrderByOrder(9L)).thenReturn("install".equals(action)
                    ? List.of(install) : "uninstall".equals(action) ? List.of(remove) : List.of(remove, install));
            var service = new ComponentInstallationStateService(repository, stepRepository);
            service.markAccepted(job, java.util.Set.of("nfs"));
            if ("markNotStarted".equals(entry)) {
                // 队列补偿先将持久化步骤标记失败，但远程操作实际从未启动。
                remove.markFailed("SUBMISSION_REJECTED");
                install.markFailed("SUBMISSION_REJECTED");
            }

            switch (entry) {
                case "complete" -> service.complete(job, false);
                case "recoverInterrupted" -> service.recoverInterrupted(job);
                case "markNotStarted" -> service.markNotStarted(job);
                default -> throw new IllegalArgumentException(entry);
            }

            if ("reinstall".equals(action)) {
                assertThat(state.getStatus()).isEqualTo("failed");
                assertThat(state.getLastErrorCode()).isEqualTo("COMPONENT_REINSTALL_NOT_STARTED");
                assertThat(state.getLastJobId()).isEqualTo(9L);
            } else {
                assertThat(state.getStatus()).isEqualTo("install".equals(action) ? "not_installed" : "installed");
                assertThat(state.getLastErrorCode()).isNull();
                assertThat(state.getLastJobId()).isEqualTo("install".equals(action) ? null : 3L);
            }
            assertThat(state.getInstalledVersion()).isEqualTo("install".equals(action) ? null : "previous-version");
        }
    }

    private Fixture operation(String type) {
        Fixture fixture = fixture(null);
        when(fixture.job().getType()).thenReturn(type);
        fixture.state().markInstalled("1.0", 3L);
        fixture.service().markAccepted(fixture.job(), java.util.Set.of("nfs"));
        org.mockito.Mockito.clearInvocations(fixture.states());
        return fixture;
    }

    private Fixture fixture(String skipReason) {
        Cluster cluster = mock(Cluster.class);
        when(cluster.getId()).thenReturn(1L);
        Job job = mock(Job.class);
        when(job.getId()).thenReturn(7L);
        when(job.getType()).thenReturn("install");
        when(job.getCluster()).thenReturn(cluster);

        ClusterComponentState state = new ClusterComponentState(cluster, "nfs");
        state.markInstalling(job.getId());
        JobStep step = new JobStep(job, "部署 NFS 组件", 1, "nfs");
        if (skipReason != null) step.markSkipped(skipReason);

        ClusterComponentStateRepository states = mock(ClusterComponentStateRepository.class);
        when(states.findByClusterIdAndComponentKey(1L, "nfs")).thenReturn(Optional.of(state));
        JobStepRepository steps = mock(JobStepRepository.class);
        when(steps.findByJobIdOrderByOrder(7L)).thenReturn(List.of(step));
        return new Fixture(new ComponentInstallationStateService(states, steps), job, state, step, states);
    }

    private record Fixture(
            ComponentInstallationStateService service,
            Job job,
            ClusterComponentState state,
            JobStep step,
            ClusterComponentStateRepository states) {
    }
}
