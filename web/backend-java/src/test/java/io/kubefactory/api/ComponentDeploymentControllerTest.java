package io.kubefactory.api;

import io.kubefactory.installer.ComponentDeploymentService;
import io.kubefactory.installer.ComponentDeploymentConflictException;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ComponentDeploymentControllerTest {
    @Test void acceptedResponseExposesOneJobId() throws Exception {
        var service = mock(ComponentDeploymentService.class);
        when(service.start(eq(3L), any())).thenReturn(11L);
        var mvc = MockMvcBuilders.standaloneSetup(new ComponentDeploymentController(service))
                .setControllerAdvice(new ApiExceptionHandler()).build();
        mvc.perform(post("/api/clusters/3/components/deploy").contentType("application/json")
                .content("{\"configuration_version\":1,\"confirmed\":true,\"changes\":[]}"))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.job_id").value(11))
                .andExpect(jsonPath("$.status").value("pending"));
        verify(service).start(eq(3L), any());
    }

    @Test void staleDeploymentGetsItsOwnConflictCode() throws Exception {
        var service = mock(ComponentDeploymentService.class);
        when(service.start(eq(3L), any())).thenThrow(new ComponentDeploymentConflictException("组件状态已变化"));
        var mvc = MockMvcBuilders.standaloneSetup(new ComponentDeploymentController(service))
                .setControllerAdvice(new ApiExceptionHandler()).build();
        mvc.perform(post("/api/clusters/3/components/deploy").contentType("application/json")
                .content("{\"configuration_version\":1,\"confirmed\":true,\"changes\":[]}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("COMPONENT_DEPLOYMENT_STALE"));
    }
}
