package io.kubefactory.installer;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.stereotype.Service;

@Service
public class InstallConfirmationService {
    private final InstallPreviewService previews;
    private final InstallConfirmationRepository confirmations;
    private final InstallerAdmission admission;
    private final InstallService installs;
    private final InstallationSnapshotService snapshots;
    private final ObjectMapper mapper;

    InstallConfirmationService(InstallPreviewService previews, InstallConfirmationRepository confirmations,
            InstallerAdmission admission, InstallService installs, InstallationSnapshotService snapshots, ObjectMapper mapper) {
        this.previews = previews;
        this.confirmations = confirmations;
        this.admission = admission;
        this.installs = installs;
        this.snapshots = snapshots;
        this.mapper = mapper;
    }

    public record Preview(@JsonProperty("confirmation_id") String confirmationId,
                          @JsonProperty("precheck_job_id") long precheckJobId,
                          @JsonProperty("expires_at") LocalDateTime expiresAt,
                          List<PlannedComponentVersions.Version> versions) { }

    public Preview preview(long clusterId) {
        confirmations.deleteByExpiresAtBeforeAndJobIdIsNull(LocalDateTime.now());
        var context = previews.context(clusterId);
        var precheck = previews.requirePrecheck(clusterId, context.fingerprint());
        var versions = previews.versions(context);
        try {
            var confirmation = confirmations.saveAndFlush(new InstallConfirmation(clusterId, precheck.getId(),
                    context.fingerprint(), mapper.writeValueAsString(versions)));
            return new Preview(confirmation.getId(), precheck.getId(), confirmation.getExpiresAt(), versions);
        } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
            throw new IllegalStateException("安装确认版本生成失败", exception);
        }
    }

    public long start(long clusterId, String confirmationId) {
        return start(clusterId, confirmationId, null);
    }

    public long start(long clusterId, String confirmationId, List<String> selectedSteps) {
        return admission.submitIdempotent(clusterId,
                () -> { Long accepted = require(clusterId, confirmationId).getJobId(); return accepted == null ? 0L : accepted; },
                () -> {
                    InstallConfirmation confirmation = require(clusterId, confirmationId);
                    if (!confirmation.getExpiresAt().isAfter(LocalDateTime.now())) {
                        throw InstallPreviewService.stale("安装确认已过期，请重新核对安装版本");
                    }
                    var context = previews.context(clusterId);
                    long precheck = previews.requirePrecheck(clusterId, context.fingerprint()).getId();
                    if (precheck != confirmation.getPrecheckJobId() || !context.fingerprint().equals(confirmation.getFingerprint())) {
                        throw InstallPreviewService.stale("安装配置或介质已变化，请重新预检查并确认");
                    }
                    context.plan().select(selectedSteps);
                    long jobId = selectedSteps == null ? installs.start(clusterId) : installs.start(clusterId, selectedSteps);
                    // 安装计划在内部再次生成；事务提交前核对最终冻结的快照，失败则任务不会调度。
                    if (!confirmation.getFingerprint().equals(previews.fingerprint(snapshots.payloadForJob(jobId), context.plan()))) {
                        throw InstallPreviewService.stale("安装受理期间配置发生变化，请重新预检查并确认");
                    }
                    confirmation.accept(jobId);
                    confirmations.save(confirmation);
                    return jobId;
                });
    }

    private InstallConfirmation require(long clusterId, String id) {
        if (id == null || !id.matches("[a-f0-9-]{36}")) throw InstallPreviewService.stale("请先核对版本并完成安装二次确认");
        return confirmations.findById(id).filter(value -> value.getClusterId() == clusterId)
                .orElseThrow(() -> InstallPreviewService.stale("安装确认不存在或不属于当前集群"));
    }
}
