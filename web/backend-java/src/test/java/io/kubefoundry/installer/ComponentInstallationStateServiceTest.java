package io.kubefoundry.installer;

import io.kubefoundry.cluster.Cluster;
import io.kubefoundry.cluster.ClusterComponentState;
import io.kubefoundry.cluster.ClusterComponentStateRepository;
import io.kubefoundry.job.Job;
import io.kubefoundry.job.JobStep;
import io.kubefoundry.job.JobStepRepository;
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
