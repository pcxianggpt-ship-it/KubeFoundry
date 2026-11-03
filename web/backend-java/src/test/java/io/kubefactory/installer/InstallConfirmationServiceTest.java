package io.kubefactory.installer;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.kubefactory.cluster.Cluster;
import io.kubefactory.job.Job;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class InstallConfirmationServiceTest {
    InstallPreviewService previews = mock(InstallPreviewService.class);
    InstallConfirmationRepository confirmations = mock(InstallConfirmationRepository.class);
    InstallerAdmission admission = mock(InstallerAdmission.class);
    InstallService installs = mock(InstallService.class);
    InstallationSnapshotService snapshots = mock(InstallationSnapshotService.class);
    InstallConfirmationService service = new InstallConfirmationService(previews, confirmations, admission, installs, snapshots, new ObjectMapper());
    InstallConfirmation confirmation;
    InstallPreviewService.Context context;
    Job precheck;

    @BeforeEach void fixture() {
        confirmation = new InstallConfirmation(1, 70, "a".repeat(64), "[]");
        when(confirmations.findById(confirmation.getId())).thenReturn(Optional.of(confirmation));
        context = new InstallPreviewService.Context(new Cluster("fixture"), null, new InstallPlan(List.of()), "a".repeat(64));
        when(previews.context(1)).thenReturn(context);
        precheck = new Job(new Cluster("fixture"), "precheck");
        ReflectionTestUtils.setField(precheck, "id", 70L);
        when(previews.requirePrecheck(eq(1L), anyString())).thenReturn(precheck);
        when(previews.fingerprint(any(), any())).thenReturn("a".repeat(64));
        when(installs.start(1)).thenReturn(99L);
        when(admission.submitIdempotent(eq(1L), any(), any())).thenAnswer(call -> {
            long existing = call.getArgument(1, LongSupplier.class).getAsLong();
            return existing > 0 ? existing : call.getArgument(2, LongSupplier.class).getAsLong();
        });
    }

    @Test void retriesReturnTheSameAcceptedJobEvenAfterExpiry() {
        assertThat(service.start(1, confirmation.getId())).isEqualTo(99);
        ReflectionTestUtils.setField(confirmation, "expiresAt", LocalDateTime.now().minusDays(1));
        assertThat(service.start(1, confirmation.getId())).isEqualTo(99);
        verify(installs, times(1)).start(1);
    }

    @Test void missingExpiredOrChangedConfirmationNeverStartsAnInstallation() {
        assertThatThrownBy(() -> service.start(1, null)).hasMessageContaining("二次确认");
        ReflectionTestUtils.setField(confirmation, "expiresAt", LocalDateTime.now().minusMinutes(1));
        assertThatThrownBy(() -> service.start(1, confirmation.getId())).hasMessageContaining("过期");
        ReflectionTestUtils.setField(confirmation, "expiresAt", LocalDateTime.now().plusMinutes(1));
        when(previews.context(1)).thenReturn(new InstallPreviewService.Context(context.cluster(), null, context.plan(), "b".repeat(64)));
        assertThatThrownBy(() -> service.start(1, confirmation.getId())).hasMessageContaining("变化");
        verifyNoInteractions(installs);
    }

    @Test void latestPrecheckAndFinalFrozenSnapshotMustMatch() {
        ReflectionTestUtils.setField(precheck, "id", 71L);
        assertThatThrownBy(() -> service.start(1, confirmation.getId())).hasMessageContaining("变化");
        verifyNoInteractions(installs);
        ReflectionTestUtils.setField(precheck, "id", 70L);
        when(previews.fingerprint(any(), any())).thenReturn("b".repeat(64));
        assertThatThrownBy(() -> service.start(1, confirmation.getId())).hasMessageContaining("受理期间");
        assertThat(confirmation.getJobId()).isNull();
    }

    @Test void anotherClusterCannotUseThisConfirmation() {
        when(admission.submitIdempotent(eq(2L), any(), any())).thenAnswer(call -> call.getArgument(1, LongSupplier.class).getAsLong());
        assertThatThrownBy(() -> service.start(2, confirmation.getId())).hasMessageContaining("不属于当前集群");
        verifyNoInteractions(installs);
    }

    @Test void forwardsSelectionAndKeepsTheFirstAcceptedJobOnRetry() {
        InstallPlan plan = new InstallPlanFactory(java.nio.file.Path.of("D:/repo")).create();
        when(previews.context(1)).thenReturn(new InstallPreviewService.Context(context.cluster(), null, plan, "a".repeat(64)));
        List<String> selected = List.of("16-install-containerd");
        when(installs.start(1, selected)).thenReturn(99L);

        assertThat(service.start(1, confirmation.getId(), selected)).isEqualTo(99);
        assertThat(service.start(1, confirmation.getId(), List.of("10-setup-yum-source"))).isEqualTo(99);
        verify(installs, times(1)).start(1, selected);
        verifyNoMoreInteractions(installs);
    }

    @Test void invalidSelectionsCannotStartAnInstallation() {
        assertThatThrownBy(() -> service.start(1, confirmation.getId(), List.of())).hasMessageContaining("至少选择");
        assertThatThrownBy(() -> service.start(1, confirmation.getId(), List.of("unknown"))).hasMessageContaining("未知安装步骤");
        verifyNoInteractions(installs);
    }
}
