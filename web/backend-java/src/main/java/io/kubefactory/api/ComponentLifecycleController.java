package io.kubefactory.api;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.kubefactory.installer.ComponentLifecycleService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/clusters/{clusterId}/components/{groupKey}")
public class ComponentLifecycleController {
    private final ComponentLifecycleService lifecycle;

    public ComponentLifecycleController(ComponentLifecycleService lifecycle) { this.lifecycle = lifecycle; }

    @PostMapping("/{action:install|uninstall|reinstall}")
    public ResponseEntity<InstallerController.JobAccepted> start(@PathVariable long clusterId,
            @PathVariable String groupKey, @PathVariable String action, @RequestBody OperationRequest request) {
        if (request == null) throw new IllegalArgumentException("组件操作请求不能为空");
        long jobId = lifecycle.start(clusterId, groupKey, action, request.confirmation(), request.clearData());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(new InstallerController.JobAccepted(jobId, "pending"));
    }

    public record OperationRequest(String confirmation, @JsonProperty("clear_data") boolean clearData) { }
}
