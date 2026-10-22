package io.kubefoundry.api;

import io.kubefoundry.installer.ComponentDeploymentService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/clusters/{clusterId}/components")
public class ComponentDeploymentController {
    private final ComponentDeploymentService deployments;
    public ComponentDeploymentController(ComponentDeploymentService deployments) { this.deployments = deployments; }
    @PostMapping("/deploy")
    public ResponseEntity<InstallerController.JobAccepted> deploy(@PathVariable long clusterId,
            @RequestBody ComponentDeploymentService.Request request) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(
                new InstallerController.JobAccepted(deployments.start(clusterId, request), "pending"));
    }
}
