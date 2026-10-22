package io.kubefoundry.api;

import io.kubefoundry.installer.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class EtcdImportControllerTest {
    @Test void acceptsMultipartWithoutTriggeringRecoveryAndReturnsTheIndependentImportJob() throws Exception {
        var service = mock(EtcdImportService.class);
        when(service.start(eq(1L), any())).thenReturn(new EtcdImportService.Accepted("fixture", 99, "queued"));
        var mvc = MockMvcBuilders.standaloneSetup(new EtcdImportController(service)).setControllerAdvice(new ApiExceptionHandler()).build();
        mvc.perform(multipart("/api/clusters/1/etcd-imports").file(new MockMultipartFile("file", "original.db", "application/octet-stream", new byte[]{1})))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.job_id").value(99))
                .andExpect(jsonPath("$.status").value("queued")).andExpect(jsonPath("$.path").doesNotExist());
        mvc.perform(multipart("/api/clusters/1/etcd-imports")).andExpect(status().isBadRequest());
        verify(service, times(1)).start(eq(1L), any());
    }

    @Test void returnsAnImportSpecificValidationMessage() throws Exception {
        var service = mock(EtcdImportService.class);
        when(service.start(eq(1L), any())).thenThrow(new EtcdImportException("快照文件名无效"));
        var mvc = MockMvcBuilders.standaloneSetup(new EtcdImportController(service)).setControllerAdvice(new ApiExceptionHandler()).build();
        mvc.perform(multipart("/api/clusters/1/etcd-imports").file(new MockMultipartFile("file", "bad.db", "application/octet-stream", new byte[]{1})))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("ETCD_IMPORT_INVALID"))
                .andExpect(jsonPath("$.message").value("快照文件名无效"));
    }
}
