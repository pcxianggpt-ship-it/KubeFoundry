package io.kubefoundry.installer;

import io.kubefoundry.cluster.ClusterComponentState;
import io.kubefoundry.cluster.ClusterComponentStateRepository;
import io.kubefoundry.job.Job;
import io.kubefoundry.job.JobStep;
import io.kubefoundry.job.JobStepRepository;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Applies component installation state transitions only when the owning job still matches. */
@Service
public class ComponentInstallationStateService {
    public static final String DEPLOY_JOB_TYPE = "component_deploy";
    public static final String JOB_TYPE = "component_install";
    public static final String UNINSTALL_JOB_TYPE = "component_uninstall";
    public static final String REINSTALL_JOB_TYPE = "component_reinstall";

    private final ClusterComponentStateRepository states;
    private final JobStepRepository steps;

    public ComponentInstallationStateService(
            ClusterComponentStateRepository states, JobStepRepository steps) {
        this.states = states;
        this.steps = steps;
    }

    @Transactional
    public void markAccepted(Job job, Set<String> groupKeys) {
        if (!isComponentJob(job)) return;
        if (groupKeys == null || groupKeys.isEmpty()) {
            throw new IllegalArgumentException("组件安装任务缺少组件组");
        }
        for (String groupKey : new LinkedHashSet<>(groupKeys)) {
            ClusterComponentState state = requireState(job, groupKey);
            String action = action(job, groupKey);
            boolean destructive = !"install".equals(action);
            if (destructive && !Set.of(ClusterComponentState.INSTALLED, ClusterComponentState.FAILED)
                    .contains(state.getStatus())) {
                throw new IllegalStateException("组件组当前不可卸载或重装: " + groupKey);
            }
            if (!destructive && !ClusterComponentState.NOT_INSTALLED.equals(state.getStatus())
                    && !ClusterComponentState.FAILED.equals(state.getStatus())
                    && !(Set.of("resume", "rerun").contains(job.getRunMode())
                            && ClusterComponentState.INSTALLED.equals(state.getStatus()))) {
                throw new IllegalStateException("组件组当前不可安装: " + groupKey);
            }
            state.markRunning("uninstall".equals(action) ? ClusterComponentState.UNINSTALLING
                    : "reinstall".equals(action) ? ClusterComponentState.REINSTALLING
                    : ClusterComponentState.INSTALLING, job.getId());
            states.save(state);
        }
    }

    @Transactional
    public void onStepSucceeded(Job job, String groupKey) {
        if (!isComponentJob(job) || groupKey == null || groupKey.isBlank()) return;
        ClusterComponentState state = stateOwnedBy(job, groupKey);
        if (state == null) return;
        List<JobStep> groupSteps = groupSteps(job.getId(), groupKey);
        if (!groupSteps.isEmpty() && groupSteps.stream().allMatch(ComponentInstallationStateService::satisfied)) {
            markSatisfied(state, job, groupKey);
            states.save(state);
        }
    }

    @Transactional
    public void resetCluster(long clusterId) {
        for (ClusterComponentState state : states.findByClusterIdOrderByComponentKey(clusterId)) {
            state.reset();
            states.save(state);
        }
    }

    @Transactional
    public void complete(Job job, boolean success) {
        if (!isComponentJob(job)) return;
        for (String groupKey : groupKeys(job.getId())) {
            ClusterComponentState state = stateOwnedBy(job, groupKey);
            if (state == null) continue;
            List<JobStep> groupSteps = groupSteps(job.getId(), groupKey);
            if (groupSteps.stream().allMatch(ComponentInstallationStateService::satisfied)) {
                markSatisfied(state, job, groupKey);
            } else if (groupSteps.stream().anyMatch(step -> "failed".equals(step.getStatus()))) {
                state.markFailed(failureCode(job, groupKey, "FAILED"), job.getId());
            } else if (success) {
                state.markFailed("COMPONENT_STATE_INCOMPLETE", job.getId());
            } else if (groupSteps.stream().allMatch(ComponentInstallationStateService::notStarted)) {
                restoreUnstarted(state, job, groupKey);
            } else {
                state.markFailed(failureCode(job, groupKey, "FAILED"), job.getId());
            }
            states.save(state);
        }
    }

    @Transactional
    public void recoverInterrupted(Job job) {
        if (!isComponentJob(job)) return;
        for (String groupKey : groupKeys(job.getId())) {
            ClusterComponentState state = stateOwnedBy(job, groupKey);
            if (state == null) continue;
            List<JobStep> groupSteps = groupSteps(job.getId(), groupKey);
            if (groupSteps.stream().allMatch(ComponentInstallationStateService::satisfied)) {
                markSatisfied(state, job, groupKey);
            } else if (groupSteps.stream().allMatch(ComponentInstallationStateService::notStarted)) {
                restoreUnstarted(state, job, groupKey);
            } else {
                state.markFailed(failureCode(job, groupKey, "INTERRUPTED"), job.getId());
            }
            states.save(state);
        }
    }

    @Transactional
    public void markNotStarted(Job job) {
        if (!isComponentJob(job)) return;
        for (String groupKey : groupKeys(job.getId())) {
            ClusterComponentState state = stateOwnedBy(job, groupKey);
            if (state == null) continue;
            restoreUnstarted(state, job, groupKey);
            states.save(state);
        }
    }

    private ClusterComponentState requireState(Job job, String groupKey) {
        return states.findByClusterIdAndComponentKey(job.getCluster().getId(), groupKey)
                .orElseThrow(() -> new IllegalArgumentException("组件组状态不存在: " + groupKey));
    }

    private ClusterComponentState stateOwnedBy(Job job, String groupKey) {
        ClusterComponentState state = states.findByClusterIdAndComponentKey(job.getCluster().getId(), groupKey)
                .orElse(null);
        return state != null && job.getId().equals(state.getLastJobId()) ? state : null;
    }

    private List<JobStep> groupSteps(long jobId, String groupKey) {
        return steps.findByJobIdOrderByOrder(jobId).stream()
                .filter(step -> groupKey.equals(step.getComponentGroupKey())).toList();
    }

    private Set<String> groupKeys(long jobId) {
        Set<String> values = new LinkedHashSet<>();
        for (JobStep step : steps.findByJobIdOrderByOrder(jobId)) {
            if (step.getComponentGroupKey() != null && !step.getComponentGroupKey().isBlank()) {
                values.add(step.getComponentGroupKey());
            }
        }
        return values;
    }

    private static boolean isComponentJob(Job job) {
        return job != null && supportsJobType(job.getType());
    }

    private static boolean satisfied(JobStep step) {
        return "success".equals(step.getStatus())
                || ("skipped".equals(step.getStatus())
                        && Set.of("PREVERIFY_SATISFIED", "RESUME_SOURCE_SUCCEEDED")
                                .contains(step.getStatusReason()));
    }

    private static boolean notStarted(JobStep step) {
        return "pending".equals(step.getStatus())
                || ("skipped".equals(step.getStatus()) && "JOB_ABORTED".equals(step.getStatusReason()));
    }

    public static boolean supportsJobType(String jobType) {
        return JOB_TYPE.equals(jobType) || UNINSTALL_JOB_TYPE.equals(jobType)
                || DEPLOY_JOB_TYPE.equals(jobType) || REINSTALL_JOB_TYPE.equals(jobType) || "install".equals(jobType);
    }

    private void restoreUnstarted(ClusterComponentState state, Job job, String groupKey) {
        // 批量重装已保存目标配置，尚未执行时远端仍是旧配置，必须保留待重装提示。
        if (DEPLOY_JOB_TYPE.equals(job.getType()) && "reinstall".equals(action(job, groupKey))) {
            state.markFailed("COMPONENT_REINSTALL_NOT_STARTED", job.getId());
        } else {
            state.restoreBeforeOperation();
        }
    }

    private String action(Job job, String groupKey) {
        if (UNINSTALL_JOB_TYPE.equals(job.getType())) return "uninstall";
        if (REINSTALL_JOB_TYPE.equals(job.getType())) return "reinstall";
        if (!DEPLOY_JOB_TYPE.equals(job.getType())) return "install";
        List<JobStep> group = groupSteps(job.getId(), groupKey);
        boolean removal = group.stream().anyMatch(step -> ("uninstall-component-" + groupKey).equals(step.getStepKey()));
        return removal ? (group.size() > 1 ? "reinstall" : "uninstall") : "install";
    }

    private void markSatisfied(ClusterComponentState state, Job job, String groupKey) {
        if ("uninstall".equals(action(job, groupKey))) state.markUninstalled(job.getId());
        else state.markInstalled(null, job.getId());
    }

    private String failureCode(Job job, String groupKey, String suffix) {
        return "COMPONENT_" + action(job, groupKey).toUpperCase(java.util.Locale.ROOT) + "_" + suffix;
    }
}
