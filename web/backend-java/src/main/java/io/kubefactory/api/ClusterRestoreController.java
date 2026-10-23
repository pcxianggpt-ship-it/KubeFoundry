package io.kubefactory.api;

import io.kubefactory.installer.ClusterRestoreService;
import io.kubefactory.installer.EtcdBackupService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/clusters/{clusterId}")
public class ClusterRestoreController {
    private final EtcdBackupService backups;
    private final ClusterRestoreService restores;
    public ClusterRestoreController(EtcdBackupService backups, ClusterRestoreService restores) {
        this.backups = backups;
        this.restores = restores;
    }
    @GetMapping("/etcd-backups")
    public EtcdBackupService.Catalog list(@PathVariable long clusterId) { return backups.list(clusterId); }
    @PostMapping("/restore")
    public ResponseEntity<InstallerController.JobAccepted> restore(@PathVariable long clusterId,
            @RequestBody ClusterRestoreService.Request request) {
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(new InstallerController.JobAccepted(restores.start(clusterId, request), "pending"));
    }
}
