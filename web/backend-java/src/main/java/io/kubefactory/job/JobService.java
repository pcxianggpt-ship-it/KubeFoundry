package io.kubefactory.job;

import io.kubefactory.cluster.Cluster;
import io.kubefactory.cluster.ClusterRepository;
import io.kubefactory.cluster.Node;
import io.kubefactory.cluster.NodeRepository;
import io.kubefactory.installer.ComponentInstallationStateService;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class JobService {

    private final ClusterRepository clusters;
    private final NodeRepository nodes;
    private final JobRepository jobs;
    private final JobStepRepository steps;
    private final JobStepNodeRepository stepNodes;
    private final JobExecutor executor;
    private final EventService events;
    private final JobSubmissionFailureHandler submissionFailures;
    private final ComponentInstallationStateService componentStates;
    private io.kubefactory.installer.JobComponentVersionService componentVersions;

    @org.springframework.beans.factory.annotation.Autowired
    void componentVersions(io.kubefactory.installer.JobComponentVersionService versions) { componentVersions = versions; }

    private void recordComponentVersions(Job job) {
        if (componentVersions == null || !"install".equals(job.getType())) return;
        try { componentVersions.collect(job); }
        catch (RuntimeException exception) {
            events.publish(job.getId(), "versions.status", Map.of("status", "unverified", "message", "组件版本报告采集未完成"));
        }
    }

    public JobService(
            ClusterRepository clusters,
            NodeRepository nodes,
            JobRepository jobs,
            JobStepRepository steps,
            JobStepNodeRepository stepNodes,
            JobExecutor executor,
            EventService events,
            JobSubmissionFailureHandler submissionFailures,
            ComponentInstallationStateService componentStates) {
        this.clusters = clusters;
        this.nodes = nodes;
        this.jobs = jobs;
        this.steps = steps;
        this.stepNodes = stepNodes;
        this.executor = executor;
        this.events = events;
        this.submissionFailures = submissionFailures;
        this.componentStates = componentStates;
    }

    @Transactional
    public long submit(JobDefinition definition) {
        validate(definition);
        Cluster cluster = clusters.findById(definition.clusterId())
                .orElseThrow(() -> new IllegalArgumentException("集群不存在: " + definition.clusterId()));
        Map<Long, Node> operationNodes = resolveNodes(definition);
        Job sourceJob = resolveSourceJob(definition, cluster);
        Job job = jobs.saveAndFlush(new Job(cluster, definition.type(), sourceJob, definition.runMode()));
        try {
            for (StepDefinition stepDefinition : definition.steps().stream()
                    .sorted(Comparator.comparingInt(StepDefinition::order)).toList()) {
                JobStep step = steps.saveAndFlush(
                        new JobStep(job, stepDefinition.name(), stepDefinition.order(),
                                stepDefinition.componentGroupKey(), stepDefinition.stepKey(),
                                stepDefinition.stageKey(), stepDefinition.stageName(),
                                stepDefinition.stageOrder(), stepDefinition.stepOrderInStage()));
                for (NodeOperation operation : stepDefinition.nodes()) {
                    Node node = operationNodes.get(operation.nodeId());
                    stepNodes.save(new JobStepNode(step, node));
                }
            }
            Set<String> componentGroupKeys = definition.componentGroupKeys();
            if (ComponentInstallationStateService.supportsJobType(job.getType())
                    && !componentGroupKeys.isEmpty()) {
                componentStates.markAccepted(job, componentGroupKeys);
            }
            submitAfterCommit(job.getId(), definition);
        } catch (RuntimeException exception) {
            jobs.deleteById(job.getId());
            throw exception;
        }
        return job.getId();
    }

    private Job resolveSourceJob(JobDefinition definition, Cluster cluster) {
        if (definition.sourceJobId() == null) return null;
        Job sourceJob = jobs.findById(definition.sourceJobId())
                .orElseThrow(() -> new IllegalArgumentException(
                        "来源任务不存在: " + definition.sourceJobId()));
        if (!sourceJob.getCluster().getId().equals(cluster.getId())) {
            throw new IllegalArgumentException("来源任务必须属于同一集群");
        }
        Set<Long> visitedJobIds = new HashSet<>();
        Job lineageJob = sourceJob;
        while (lineageJob != null) {
            Long lineageJobId = lineageJob.getId();
            if (lineageJobId == null || !visitedJobIds.add(lineageJobId)) {
                throw new IllegalArgumentException("来源任务血缘存在循环");
            }
            if (!lineageJob.getCluster().getId().equals(cluster.getId())) {
                throw new IllegalArgumentException("来源任务血缘必须属于同一集群");
            }
            lineageJob = lineageJob.getSourceJob();
        }
        return sourceJob;
    }

    private void submitAfterCommit(long jobId, JobDefinition definition) {
        Runnable task = () -> run(jobId, definition);
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            executor.submit(task);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    executor.submit(task);
                } catch (RuntimeException exception) {
                    try {
                        submissionFailures.compensate(jobId);
                    } catch (RuntimeException compensationFailure) {
                        exception.addSuppressed(compensationFailure);
                    }
                    throw exception;
                }
            }
        });
    }

    public int recoverInterruptedJobs() {
        List<Job> componentJobs = new java.util.ArrayList<>();
        for (String type : List.of(ComponentInstallationStateService.JOB_TYPE,
                "component_uninstall", "component_reinstall", "component_deploy")) {
            componentJobs.addAll(jobs.findByTypeAndStatusIn(type, List.of("pending", "running")));
        }
        for (Job job : componentJobs) {
            job.markInterrupted();
            jobs.save(job);
            componentStates.recoverInterrupted(job);
        }
        List<Job> installJobs = jobs.findByTypeAndStatusIn("install", List.of("pending", "running"));
        for (Job job : installJobs) {
            job.markInterrupted();
            jobs.save(job);
            componentStates.recoverInterrupted(job);
            clusters.findById(job.getCluster().getId()).ifPresent(cluster -> {
                cluster.markInstallationFinished(false);
                clusters.save(cluster);
            });
        }
        List<Job> resetJobs = jobs.findByTypeAndStatusIn("reset", List.of("pending", "running"));
        for (Job job : resetJobs) {
            job.markInterrupted();
            jobs.save(job);
            clusters.findById(job.getCluster().getId()).ifPresent(cluster -> {
                cluster.markResetFailed();
                clusters.save(cluster);
            });
        }
        List<Job> restoreJobs = new java.util.ArrayList<>(jobs.findByTypeAndStatusIn("restore", List.of("pending", "running")));
        restoreJobs.addAll(jobs.findByTypeAndStatusIn("etcd_import", List.of("pending", "running")));
        for (Job job : restoreJobs) {
            job.markInterrupted();
            jobs.save(job);
        }
        return componentJobs.size() + installJobs.size() + resetJobs.size() + restoreJobs.size()
                + jobs.replaceStatus("running");
    }

    @EventListener(ApplicationReadyEvent.class)
    public void recoverOnStartup() {
        recoverInterruptedJobs();
    }

    public List<Job> list(Long clusterId) {
        return clusterId == null
                ? jobs.findAllByOrderByIdDesc()
                : jobs.findByClusterIdOrderByIdDesc(clusterId);
    }

    public Job get(long jobId) {
        return jobs.findById(jobId)
                .orElseThrow(() -> new JobNotFoundException(jobId));
    }

    public List<JobStep> listSteps(long jobId) {
        get(jobId);
        return steps.findByJobIdOrderByOrder(jobId);
    }

    public List<JobStepNode> listStepNodes(long stepId) {
        return stepNodes.findByStepIdOrderById(stepId);
    }

    private void run(long jobId, JobDefinition definition) {
        Job job = get(jobId);
        job.markRunning();
        jobs.saveAndFlush(job);
        events.publish(jobId, "job.status", Map.of("status", "running"));

        try {
            boolean componentAwareJob = ComponentInstallationStateService.supportsJobType(job.getType());
            Set<String> failedComponentGroups = new HashSet<>();
            Map<Integer, JobStep> persistedSteps = listSteps(jobId).stream()
                    .collect(java.util.stream.Collectors.toMap(JobStep::getOrder, value -> value));
            for (StepDefinition stepDefinition : definition.steps().stream()
                    .sorted(Comparator.comparingInt(StepDefinition::order)).toList()) {
                JobStep step = persistedSteps.get(stepDefinition.order());
                String componentGroupKey = step.getComponentGroupKey();
                if (componentAwareJob && componentGroupKey != null
                        && failedComponentGroups.contains(componentGroupKey)) {
                    skipStep(jobId, step, "COMPONENT_GROUP_PREVIOUS_STEP_FAILED");
                    continue;
                }
                step.markRunning();
                steps.saveAndFlush(step);
                events.publish(jobId, "step.status", Map.of(
                        "step_id", step.getId(), "status", "running"));

                Map<Long, JobStepNode> persistedNodes = listStepNodes(step.getId()).stream()
                        .collect(java.util.stream.Collectors.toMap(
                                value -> value.getNode().getId(), value -> value));
                List<JobExecutor.NodeWork> work = stepDefinition.nodes().stream()
                        .map(operation -> new JobExecutor.NodeWork(operation.nodeId(), () -> {
                            JobStepNode item = persistedNodes.get(operation.nodeId());
                            item.markRunning();
                            stepNodes.saveAndFlush(item);
                            events.publish(jobId, "node.status", Map.of(
                                    "node_id", operation.nodeId(),
                                    "hostname", item.getNode().getHostname(),
                                    "status", "running"));
                            try {
                                NodeOutcome outcome = operation.run(jobId);
                                item.complete(outcome);
                                stepNodes.saveAndFlush(item);
                                if (operation.publishesOutcome()) {
                                    events.publish(jobId, "node.status", outcome.eventPayload(
                                            operation.nodeId(), item.getNode().getHostname()));
                                }
                                if (!outcome.success()) {
                                    throw new IllegalStateException(outcome.message());
                                }
                            } catch (Exception exception) {
                                boolean outcomeAlreadyRecorded = item.getExitCode() != null;
                                item.markFailed(stableMessage(exception));
                                stepNodes.saveAndFlush(item);
                                if (operation.publishesOutcome() && !outcomeAlreadyRecorded) {
                                    events.publish(jobId, "node.status", Map.of(
                                            "node_id", operation.nodeId(),
                                            "hostname", item.getNode().getHostname(),
                                            "status", "failed",
                                            "message", stableMessage(exception)));
                                }
                                throw exception;
                            }
                        })).toList();
                JobExecutor.ExecutionSummary summary = executor.executeNodes(
                        work, stepDefinition.maxWorkers(), stepDefinition.failFast());
                if ("failed".equals(summary.status())) {
                    if (componentAwareJob && componentGroupKey != null) {
                        failNodes(step, "组件组步骤执行失败");
                        step.markFailed("COMPONENT_GROUP_STEP_FAILED");
                        steps.saveAndFlush(step);
                        events.publish(jobId, "step.status", Map.of(
                                "step_id", step.getId(), "status", "failed"));
                        failedComponentGroups.add(componentGroupKey);
                        continue;
                    }
                    failStepAndJob(jobId, job, step, "节点任务失败");
                    return;
                }
                List<JobStepNode> completedNodes = listStepNodes(step.getId());
                boolean allNodesResumed = !completedNodes.isEmpty() && completedNodes.stream()
                        .allMatch(item -> "skipped".equals(item.getStatus())
                                && "RESUME_SOURCE_SUCCEEDED".equals(item.getMessage()));
                boolean allNodesPreverified = !completedNodes.isEmpty() && completedNodes.stream()
                        .allMatch(item -> "skipped".equals(item.getStatus())
                                && "PREVERIFY_SATISFIED".equals(item.getMessage()));
                if (allNodesResumed) step.markSkipped("RESUME_SOURCE_SUCCEEDED");
                else if (allNodesPreverified) step.markSkipped("PREVERIFY_SATISFIED");
                else step.markSuccess();
                steps.saveAndFlush(step);
                componentStates.onStepSucceeded(job, step.getComponentGroupKey());
                Map<String, Object> stepPayload = new HashMap<>();
                stepPayload.put("step_id", step.getId());
                stepPayload.put("status", step.getStatus());
                if (step.getStatusReason() != null) {
                    stepPayload.put("reason", step.getStatusReason());
                }
                events.publish(jobId, "step.status", Map.copyOf(stepPayload));
            }
            Set<String> componentGroupKeys = definition.componentGroupKeys();
            boolean allComponentGroupsFailed = componentAwareJob && !componentGroupKeys.isEmpty()
                    && failedComponentGroups.containsAll(componentGroupKeys);
            recordComponentVersions(job);
            if (failedComponentGroups.isEmpty()) job.markSuccess();
            else if (allComponentGroupsFailed) job.markFailed();
            else job.markPartialSuccess();
            jobs.saveAndFlush(job);
            componentStates.complete(job, !allComponentGroupsFailed);
            updateInstallStatus(job, !allComponentGroupsFailed);
            String terminalStatus = failedComponentGroups.isEmpty() ? "success"
                    : allComponentGroupsFailed ? "failed" : "partial_success";
            events.publish(jobId, "job.status", Map.of(
                    "status", terminalStatus));
        } catch (RuntimeException exception) {
            failRunningStepsAndNodes(jobId, stableMessage(exception));
            skipPendingSteps(jobId, "JOB_ABORTED");
            recordComponentVersions(job);
            job.markFailed();
            jobs.saveAndFlush(job);
            componentStates.complete(job, false);
            updateInstallStatus(job, false);
            events.publish(jobId, "job.status", Map.of("status", "failed"));
        }
    }

    private void failStepAndJob(long jobId, Job job, JobStep step, String message) {
        failNodes(step, message);
        step.markFailed(message);
        steps.saveAndFlush(step);
        events.publish(jobId, "step.status", Map.of(
                "step_id", step.getId(), "status", "failed"));
        skipPendingSteps(jobId, "JOB_ABORTED");
        recordComponentVersions(job);
        job.markFailed();
        jobs.saveAndFlush(job);
        componentStates.complete(job, false);
        updateInstallStatus(job, false);
        events.publish(jobId, "job.status", Map.of("status", "failed"));
    }

    private void updateInstallStatus(Job job, boolean success) {
        if (!"install".equals(job.getType()) && !"reset".equals(job.getType())) return;
        clusters.findById(job.getCluster().getId()).ifPresent(cluster -> {
            if ("reset".equals(job.getType())) {
                if (success) {
                    componentStates.resetCluster(cluster.getId());
                    cluster.resetInstallation();
                } else {
                    cluster.markResetFailed();
                }
            } else {
                cluster.markInstallationFinished(success);
            }
            clusters.saveAndFlush(cluster);
        });
    }

    private void failRunningStepsAndNodes(long jobId, String message) {
        for (JobStep step : listSteps(jobId)) {
            if ("running".equals(step.getStatus())) {
                failNodes(step, message);
                step.markFailed(message);
                steps.saveAndFlush(step);
                events.publish(jobId, "step.status", Map.of(
                        "step_id", step.getId(), "status", "failed"));
            }
        }
    }

    private void failNodes(JobStep step, String message) {
        for (JobStepNode node : listStepNodes(step.getId())) {
            if ("success".equals(node.getStatus()) || "failed".equals(node.getStatus())) {
                continue;
            }
            node.markFailed(message);
            stepNodes.saveAndFlush(node);
            events.publish(step.getJob().getId(), "node.status", Map.of(
                    "node_id", node.getNode().getId(),
                    "hostname", node.getNode().getHostname(),
                    "status", "failed",
                    "message", message));
        }
    }

    private void skipStep(long jobId, JobStep step, String reason) {
        for (JobStepNode node : listStepNodes(step.getId())) {
            if ("success".equals(node.getStatus()) || "failed".equals(node.getStatus())
                    || "skipped".equals(node.getStatus())) {
                continue;
            }
            node.markSkipped(reason);
            stepNodes.saveAndFlush(node);
            events.publish(jobId, "node.status", Map.of(
                    "node_id", node.getNode().getId(),
                    "hostname", node.getNode().getHostname(),
                    "status", "skipped",
                    "message", reason));
        }
        step.markSkipped(reason);
        steps.saveAndFlush(step);
        events.publish(jobId, "step.status", Map.of(
                "step_id", step.getId(), "status", "skipped", "reason", reason));
    }

    private void skipPendingSteps(long jobId, String reason) {
        for (JobStep pending : listSteps(jobId)) {
            if ("pending".equals(pending.getStatus())) skipStep(jobId, pending, reason);
        }
    }

    private static void validate(JobDefinition definition) {
        if (definition == null) throw new IllegalArgumentException("任务定义不能为空");
        if (definition.type() == null || definition.type().isBlank()) {
            throw new IllegalArgumentException("任务类型不能为空");
        }
        if (definition.steps() == null || definition.steps().isEmpty()) {
            throw new IllegalArgumentException("任务步骤不能为空");
        }
        Set<Integer> orders = new HashSet<>();
        Set<String> stepKeys = new HashSet<>();
        for (StepDefinition step : definition.steps()) {
            if (step == null || step.name() == null || step.name().isBlank()) {
                throw new IllegalArgumentException("任务步骤名称不能为空");
            }
            if (!orders.add(step.order())) throw new IllegalArgumentException("任务步骤顺序不能重复");
            if (!stepKeys.add(step.stepKey())) {
                throw new IllegalArgumentException("同一任务的步骤键不能重复");
            }
            if (step.nodes() == null) throw new IllegalArgumentException("节点任务列表不能为空");
            if (step.maxWorkers() < 1) throw new IllegalArgumentException("节点并发数必须大于 0");
            Set<Long> nodeIds = new HashSet<>();
            for (NodeOperation operation : step.nodes()) {
                if (operation == null) throw new IllegalArgumentException("节点任务不能为空");
                if (!nodeIds.add(operation.nodeId())) {
                    throw new IllegalArgumentException("同一步骤不能包含重复节点");
                }
            }
        }
    }

    private Map<Long, Node> resolveNodes(JobDefinition definition) {
        Map<Long, Node> resolved = new HashMap<>();
        for (StepDefinition step : definition.steps()) {
            for (NodeOperation operation : step.nodes()) {
                if (resolved.containsKey(operation.nodeId())) continue;
                Node node = nodes.findByIdAndClusterId(operation.nodeId(), definition.clusterId())
                        .orElseThrow(() -> nodes.existsById(operation.nodeId())
                                ? new IllegalArgumentException("节点不属于任务集群: " + operation.nodeId())
                                : new IllegalArgumentException("节点不存在: " + operation.nodeId()));
                resolved.put(operation.nodeId(), node);
            }
        }
        return resolved;
    }

    public record JobDefinition(
            long clusterId,
            String type,
            List<StepDefinition> steps,
            Long sourceJobId,
            String runMode) {
        public JobDefinition(long clusterId, String type, List<StepDefinition> steps) {
            this(clusterId, type, steps, null, "normal");
        }

        public JobDefinition {
            runMode = runMode == null || runMode.isBlank() ? "normal" : runMode.trim();
            if (!Set.of("normal", "resume", "rerun").contains(runMode)) {
                throw new IllegalArgumentException("不支持的任务运行模式: " + runMode);
            }
            if (!"normal".equals(runMode) && sourceJobId == null) {
                throw new IllegalArgumentException("续跑或重跑任务必须指定来源任务");
            }
            if ("normal".equals(runMode) && sourceJobId != null) {
                throw new IllegalArgumentException("普通任务不能指定来源任务");
            }
        }

        Set<String> componentGroupKeys() {
            Set<String> values = new HashSet<>();
            for (StepDefinition step : steps == null ? List.<StepDefinition>of() : steps) {
                if (step != null && step.componentGroupKey() != null
                        && !step.componentGroupKey().isBlank()) {
                    values.add(step.componentGroupKey());
                }
            }
            return values;
        }
    }

    public record StepDefinition(
            String name,
            int order,
            int maxWorkers,
            boolean failFast,
            List<NodeOperation> nodes,
            String componentGroupKey,
            String stepKey,
            String stageKey,
            String stageName,
            int stageOrder,
            int stepOrderInStage) {
        public StepDefinition {
            stepKey = normalizeStepMetadata(stepKey, "step-" + order);
            stageKey = normalizeStepMetadata(stageKey, "default");
            stageName = normalizeStepMetadata(stageName, "任务步骤");
            stageOrder = stageOrder < 1 ? 1 : stageOrder;
            stepOrderInStage = stepOrderInStage < 1 ? order : stepOrderInStage;
        }

        public StepDefinition(String name, int order, int maxWorkers, boolean failFast,
                List<NodeOperation> nodes, String componentGroupKey) {
            this(name, order, maxWorkers, failFast, nodes, componentGroupKey,
                    "step-" + order,
                    componentGroupKey == null || componentGroupKey.isBlank() ? "default" : componentGroupKey,
                    componentGroupKey == null || componentGroupKey.isBlank() ? "任务步骤" : componentGroupKey,
                    1, order);
        }

        public StepDefinition(String name, int order, int maxWorkers, boolean failFast,
                List<NodeOperation> nodes) {
            this(name, order, maxWorkers, failFast, nodes, null);
        }
        public StepDefinition(String name, int order, List<NodeOperation> nodes) {
            this(name, order, 5, false, nodes, null);
        }

        private static String normalizeStepMetadata(String value, String fallback) {
            String normalized = value == null || value.isBlank() ? fallback : value.trim();
            if (normalized.length() > 128) {
                throw new IllegalArgumentException("步骤元数据不能超过 128 个字符");
            }
            return normalized;
        }
    }

    @FunctionalInterface
    public interface JobAction {
        void run(long jobId) throws Exception;
    }

    @FunctionalInterface
    public interface OutcomeJobAction {
        NodeOutcome run(long jobId) throws Exception;
    }

    public static final class NodeOperation {
        private final long nodeId;
        private final OutcomeJobAction action;
        private final boolean publishesOutcome;

        public NodeOperation(long nodeId, JobAction action) {
            if (action == null) throw new IllegalArgumentException("节点任务不能为空");
            this.nodeId = nodeId;
            this.publishesOutcome = false;
            this.action = jobId -> {
                action.run(jobId);
                return NodeOutcome.successful();
            };
        }

        public NodeOperation(long nodeId, JobExecutor.CheckedRunnable action) {
            this(nodeId, (JobAction) ignored -> action.run());
        }

        private NodeOperation(long nodeId, OutcomeJobAction action) {
            if (action == null) throw new IllegalArgumentException("节点任务不能为空");
            this.nodeId = nodeId;
            this.action = action;
            this.publishesOutcome = true;
        }

        public static NodeOperation withOutcome(long nodeId, OutcomeJobAction action) {
            return new NodeOperation(nodeId, action);
        }

        public long nodeId() { return nodeId; }
        boolean publishesOutcome() { return publishesOutcome; }
        NodeOutcome run(long jobId) throws Exception { return action.run(jobId); }
    }

    public record NodeOutcome(
            boolean success,
            int exitCode,
            String message,
            String logPath,
            String status,
            String verificationPhase) {
        public NodeOutcome(boolean success, int exitCode, String message, String logPath) {
            this(success, exitCode, message, logPath, success ? "success" : "failed", null);
        }

        public NodeOutcome {
            status = status == null || status.isBlank() ? (success ? "success" : "failed") : status;
            if (!Set.of("success", "failed", "skipped").contains(status)) {
                throw new IllegalArgumentException("不支持的节点结果状态: " + status);
            }
            if ("failed".equals(status) == success) {
                throw new IllegalArgumentException("节点结果状态与成功标记不一致");
            }
            verificationPhase = verificationPhase == null || verificationPhase.isBlank()
                    ? null : verificationPhase;
            message = message == null || message.isBlank()
                    ? (success ? "执行成功" : "执行失败，退出码: " + exitCode)
                    : message;
            logPath = logPath == null ? "" : logPath;
        }

        public static NodeOutcome successful() {
            return new NodeOutcome(true, 0, "执行成功", "");
        }

        public static NodeOutcome preverified(String logPath) {
            return new NodeOutcome(true, 0, "PREVERIFY_SATISFIED", logPath,
                    "skipped", "before");
        }

        public static NodeOutcome resumed() {
            return new NodeOutcome(true, 0, "RESUME_SOURCE_SUCCEEDED", "", "skipped", null);
        }

        Map<String, Object> eventPayload(long nodeId, String hostname) {
            Map<String, Object> payload = new HashMap<>();
            payload.put("node_id", nodeId);
            payload.put("hostname", hostname);
            payload.put("status", status);
            if (!"skipped".equals(status)) payload.put("exit_code", exitCode);
            payload.put("message", message);
            payload.put("log_path", logPath);
            if (verificationPhase != null) payload.put("verification_phase", verificationPhase);
            return Map.copyOf(payload);
        }
    }

    private static String stableMessage(Exception exception) {
        return exception.getMessage() == null || exception.getMessage().isBlank()
                ? exception.getClass().getSimpleName() : exception.getMessage();
    }
}
