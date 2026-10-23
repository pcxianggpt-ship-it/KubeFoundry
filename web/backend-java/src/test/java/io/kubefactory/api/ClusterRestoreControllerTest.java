package io.kubefactory.api;

import io.kubefactory.installer.ClusterRestoreService;
import io.kubefactory.installer.EtcdBackupService;
import io.kubefactory.cluster.ClusterService.ResourceNotFoundException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ClusterRestoreControllerTest {
    @Test
    void listsIntegrityAndUnsupportedTopologyWithoutExposingRemotePaths() throws Exception {
        var backups = mock(EtcdBackupService.class);
        var restores = mock(ClusterRestoreService.class);
        when(backups.list(1L)).thenReturn(new EtcdBackupService.Catalog(List.of(
                new EtcdBackupService.Backup(10L, "cp-a", "kubefactory-etcd-20261016T010203Z.db",
                        "2026-10-16T01:02:03Z", 4096, 42, "a".repeat(64), "verified", "verified")),
                List.of(), false, "本期仅支持单控制节点"));
        var mvc = MockMvcBuilders.standaloneSetup(new ClusterRestoreController(backups, restores)).build();
        mvc.perform(get("/api/clusters/1/etcd-backups"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.restore_supported").value(false))
                .andExpect(jsonPath("$.items[0].node_id").value(10))
                .andExpect(jsonPath("$.items[0].created_at").value("2026-10-16T01:02:03Z"))
                .andExpect(jsonPath("$.items[0].integrity").value("verified"))
                .andExpect(jsonPath("$.items[0].path").doesNotExist());
    }

    @Test
    void acceptsOnlyTheServiceValidatedRestoreRequestAndReturnsAnIndependentJobId() throws Exception {
        var backups = mock(EtcdBackupService.class);
        var restores = mock(ClusterRestoreService.class);
        when(restores.start(eq(1L), argThat(request -> request.nodeId() == 10L && request.acknowledged()
                && "RESTORE production".equals(request.confirmationPhrase())))).thenReturn(99L);
        var mvc = MockMvcBuilders.standaloneSetup(new ClusterRestoreController(backups, restores)).build();
        mvc.perform(post("/api/clusters/1/restore").contentType(MediaType.APPLICATION_JSON).content("""
                {"node_id":10,"backup_id":"kubefactory-etcd-20261016T010203Z.db",
                 "sha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                 "acknowledged":true,"confirmation_phrase":"RESTORE production"}
                """))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.job_id").value(99))
                .andExpect(jsonPath("$.status").value("pending"));
    }

    @Test
    void rejectsMissingBodyAndFailedConfirmationWithoutAcceptingAJob() throws Exception {
        var backups = mock(EtcdBackupService.class);
        var restores = mock(ClusterRestoreService.class);
        when(restores.start(eq(1L), any())).thenThrow(new IllegalArgumentException("恢复确认不匹配"));
        var mvc = MockMvcBuilders.standaloneSetup(new ClusterRestoreController(backups, restores))
                .setControllerAdvice(new ApiExceptionHandler()).build();
        mvc.perform(post("/api/clusters/1/restore").contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        verifyNoInteractions(restores);
        mvc.perform(post("/api/clusters/1/restore").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("节点配置校验失败：恢复确认不匹配"));
    }

    @Test
    void unknownClusterDoesNotReturnAnEmptySuccessfulCatalog() throws Exception {
        var backups = mock(EtcdBackupService.class);
        var restores = mock(ClusterRestoreService.class);
        when(backups.list(404L)).thenThrow(ResourceNotFoundException.cluster(404L));
        var mvc = MockMvcBuilders.standaloneSetup(new ClusterRestoreController(backups, restores))
                .setControllerAdvice(new ApiExceptionHandler()).build();
        mvc.perform(get("/api/clusters/404/etcd-backups"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("CLUSTER_NOT_FOUND"));
        verifyNoInteractions(restores);
    }
}
