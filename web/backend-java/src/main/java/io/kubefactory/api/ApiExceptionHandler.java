package io.kubefactory.api;

import io.kubefactory.cluster.ClusterService.ResourceNotFoundException;
import io.kubefactory.cluster.ClusterService.ClusterConfigurationLockedException;
import io.kubefactory.cluster.ClusterService.NodeIdentityConflictException;
import io.kubefactory.job.JobQueueFullException;
import io.kubefactory.job.JobNotFoundException;
import io.kubefactory.installer.ActiveInstallerJobException;
import io.kubefactory.installer.InstallationReadinessException;
import io.kubefactory.installer.InstallResumeException;
import io.kubefactory.installer.ResetConfirmationMismatchException;
import io.kubefactory.installer.MinioWorkerCountException;
import io.kubefactory.ssh.NodeTestService.ActiveNodeTestException;
import io.kubefactory.cluster.ClusterComponentService.ComponentConfigurationException;
import io.kubefactory.api.ClusterJobController.ClusterJobMismatchException;
import java.util.Map;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(io.kubefactory.installer.ComponentDeploymentConflictException.class)
    public ResponseEntity<Map<String, String>> componentDeploymentConflict(
            io.kubefactory.installer.ComponentDeploymentConflictException exception) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                "code", "COMPONENT_DEPLOYMENT_STALE", "message", exception.getMessage()));
    }


    @ExceptionHandler(io.kubefactory.installer.EtcdImportException.class)
    public ResponseEntity<Map<String, String>> snapshotImport(io.kubefactory.installer.EtcdImportException exception) {
        return ResponseEntity.badRequest().body(Map.of("code", "ETCD_IMPORT_INVALID", "message", exception.getMessage()));
    }

    @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
    public ResponseEntity<Map<String, String>> snapshotTooLarge() {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body(Map.of(
                "code", "ETCD_IMPORT_TOO_LARGE", "message", "快照超过管理端允许的上传大小"));
    }

    @ExceptionHandler(io.kubefactory.installer.InstallConfirmationException.class)
    public ResponseEntity<Map<String, String>> installConfirmation(io.kubefactory.installer.InstallConfirmationException exception) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                "code", "INSTALL_CONFIRMATION_STALE", "message", exception.getMessage()));
    }

    @ExceptionHandler(MinioWorkerCountException.class)
    public ResponseEntity<Map<String, Object>> minioWorkerCount(MinioWorkerCountException exception) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                "code", "MINIO_WORKER_COUNT_INSUFFICIENT",
                "message", exception.getMessage(),
                "details", Map.of(
                        "required_workers", MinioWorkerCountException.REQUIRED_WORKERS,
                        "actual_workers", exception.actualWorkers())));
    }

    @ExceptionHandler(ClusterJobMismatchException.class)
    public ResponseEntity<Map<String, String>> clusterJobMismatch(ClusterJobMismatchException exception) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(
                "code", "CLUSTER_JOB_NOT_FOUND", "message", exception.getMessage()));
    }

    @ExceptionHandler(ResourceNotFoundException.class)
    public ResponseEntity<Map<String, String>> notFound(ResourceNotFoundException exception) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(Map.of("code", exception.code(), "message", exception.getMessage()));
    }

    @ExceptionHandler(JobNotFoundException.class)
    public ResponseEntity<Map<String, String>> jobNotFound(JobNotFoundException exception) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(Map.of("code", "JOB_NOT_FOUND", "message", exception.getMessage()));
    }

    @ExceptionHandler({IllegalArgumentException.class, HttpMessageNotReadableException.class})
    public ResponseEntity<Map<String, String>> validation(Exception exception) {
        if (exception instanceof InstallationReadinessException readiness) {
            return ResponseEntity.badRequest().body(Map.of(
                    "code", "INSTALLATION_READINESS_FAILED", "message", readiness.getMessage()));
        }
        if (exception instanceof ComponentConfigurationException component) {
            if ("COMPONENT_GROUP_READ_ONLY".equals(component.code())) {
                return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                        "code", component.code(), "message", component.getMessage()));
            }
            return ResponseEntity.badRequest().body(Map.of(
                    "code", component.code(), "message", component.getMessage()));
        }
        String detail = exception instanceof IllegalArgumentException
                ? exception.getMessage() : "请求 JSON 格式无效";
        return ResponseEntity.badRequest().body(Map.of(
                "code", "VALIDATION_ERROR",
                "message", "节点配置校验失败：" + detail));
    }

    @ExceptionHandler(JobQueueFullException.class)
    public ResponseEntity<Map<String, String>> queueFull(JobQueueFullException exception) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(Map.of(
                "code", "JOB_QUEUE_FULL",
                "message", exception.getMessage()));
    }

    @ExceptionHandler(ActiveNodeTestException.class)
    public ResponseEntity<Map<String, Object>> activeNodeTest(ActiveNodeTestException exception) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                "code", "NODE_TEST_ACTIVE",
                "message", exception.getMessage(),
                "job_id", exception.jobId()));
    }

    @ExceptionHandler(ActiveInstallerJobException.class)
    public ResponseEntity<Map<String, Object>> activeInstallerJob(
            ActiveInstallerJobException exception) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                "code", "INSTALLER_JOB_ACTIVE",
                "message", exception.getMessage(),
                "job_id", exception.jobId()));
    }

    @ExceptionHandler(InstallResumeException.class)
    public ResponseEntity<Map<String, String>> installResume(InstallResumeException exception) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                "code", exception.code(), "message", exception.getMessage()));
    }

    @ExceptionHandler(ResetConfirmationMismatchException.class)
    public ResponseEntity<Map<String, String>> resetConfirmation(
            ResetConfirmationMismatchException exception) {
        return ResponseEntity.badRequest().body(Map.of(
                "code", "RESET_CONFIRMATION_MISMATCH",
                "message", exception.getMessage()));
    }

    @ExceptionHandler(ClusterConfigurationLockedException.class)
    public ResponseEntity<Map<String, String>> configurationLocked(
            ClusterConfigurationLockedException exception) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                "code", "CLUSTER_CONFIGURATION_LOCKED",
                "message", exception.getMessage()));
    }

    @ExceptionHandler(NodeIdentityConflictException.class)
    public ResponseEntity<Map<String, Object>> nodeIdentityConflict(NodeIdentityConflictException exception) {
        Map<String, Object> details = new java.util.LinkedHashMap<>();
        if (exception.hostnameConflict() != null) {
            details.put("hostname_conflict_node_id", exception.hostnameConflict().getId());
            details.put("hostname_conflict_hostname", exception.hostnameConflict().getHostname());
        }
        if (exception.ipConflict() != null) {
            details.put("ip_conflict_node_id", exception.ipConflict().getId());
            details.put("ip_conflict_hostname", exception.ipConflict().getHostname());
        }
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                "code", exception.code(), "message", exception.getMessage(), "details", details));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<Map<String, String>> nodeIdentityConstraint(DataIntegrityViolationException exception) {
        String message = deepestMessage(exception).toUpperCase(java.util.Locale.ROOT);
        if (message.contains("UK_NODES_CLUSTER_HOSTNAME_NORMALIZED")) {
            return nodeIdentityConstraintResponse("NODE_HOSTNAME_DUPLICATE", "主机名已被当前集群的其他节点使用");
        }
        if (message.contains("UK_NODES_CLUSTER_IP_NORMALIZED")) {
            return nodeIdentityConstraintResponse("NODE_IP_DUPLICATE", "IP 地址已被当前集群的其他节点使用");
        }
        throw exception;
    }

    private static ResponseEntity<Map<String, String>> nodeIdentityConstraintResponse(String code, String message) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("code", code, "message", message));
    }

    private static String deepestMessage(Throwable exception) {
        Throwable current = exception;
        while (current.getCause() != null) current = current.getCause();
        return current.getMessage() == null ? "" : current.getMessage();
    }
}
