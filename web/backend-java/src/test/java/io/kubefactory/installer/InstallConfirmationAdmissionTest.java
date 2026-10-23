package io.kubefactory.installer;

import io.kubefactory.cluster.*;
import io.kubefactory.job.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** 用真实事务和集群行锁验证重复提交及受理后漂移的回滚。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:install-confirmation-admission;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=validate"})
class InstallConfirmationAdmissionTest {
    @Autowired InstallConfirmationService service;
    @Autowired InstallConfirmationRepository confirmations;
    @Autowired ClusterRepository clusters;
    @Autowired JobRepository jobs;
    @MockBean InstallPreviewService previews;
    @MockBean InstallService installs;
    @MockBean InstallationSnapshotService snapshots;
    Cluster cluster;
    Job precheck;
    InstallConfirmation confirmation;
    InstallPlan plan = new InstallPlan(List.of());

    @BeforeEach void fixture() {
        cluster = clusters.saveAndFlush(new Cluster("confirmation-" + UUID.randomUUID()));
        precheck = new Job(cluster, "precheck");
        precheck.markSuccess();
        precheck = jobs.saveAndFlush(precheck);
        confirmation = confirmations.saveAndFlush(new InstallConfirmation(cluster.getId(), precheck.getId(), "a".repeat(64), "[]"));
        when(previews.context(cluster.getId())).thenReturn(new InstallPreviewService.Context(cluster, null, plan, "a".repeat(64)));
        when(previews.requirePrecheck(eq(cluster.getId()), anyString())).thenReturn(precheck);
        when(previews.fingerprint(any(), any())).thenReturn("a".repeat(64));
        when(installs.start(cluster.getId())).thenAnswer(call -> jobs.saveAndFlush(new Job(cluster, "install")).getId());
    }

    @Test void concurrentRequestsWithTheSameConfirmationCreateOnlyOneJob() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<Long> request = () -> { start.await(); return service.start(cluster.getId(), confirmation.getId()); };
            Future<Long> first = pool.submit(request), second = pool.submit(request);
            start.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(second.get(10, TimeUnit.SECONDS));
            verify(installs, times(1)).start(cluster.getId());
            assertThat(jobs.findByClusterIdOrderByIdDesc(cluster.getId())).hasSize(2);
        } finally { pool.shutdownNow(); }
    }

    @Test void finalSnapshotMismatchRollsBackBothJobAndConfirmationAcceptance() {
        when(previews.fingerprint(any(), any())).thenReturn("b".repeat(64));
        assertThatThrownBy(() -> service.start(cluster.getId(), confirmation.getId())).hasMessageContaining("受理期间");
        assertThat(confirmations.findById(confirmation.getId()).orElseThrow().getJobId()).isNull();
        assertThat(jobs.findByClusterIdOrderByIdDesc(cluster.getId())).hasSize(1);
    }
}
