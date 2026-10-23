package io.kubefactory.installer;

import io.kubefactory.cluster.ClusterRepository;
import io.kubefactory.cluster.ClusterService.ClusterConfigurationLockedException;
import io.kubefactory.job.JobRepository;
import java.util.List;
import java.util.function.LongSupplier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class InstallerAdmission {

    private static final List<String> INSTALLER_TYPES = List.of(
            "install", ComponentInstallationStateService.JOB_TYPE, "component_uninstall", "component_reinstall", "component_deploy",
            "precheck", "reset", "restore", "etcd_import", "node_test");
    private static final List<String> ACTIVE_STATUSES = List.of("pending", "running");

    private final ClusterRepository clusters;
    private final JobRepository jobs;
    private final TransactionTemplate transactions;

    public InstallerAdmission(
            ClusterRepository clusters, JobRepository jobs, TransactionTemplate transactions) {
        this.clusters = clusters;
        this.jobs = jobs;
        this.transactions = transactions;
    }

    public long submit(long clusterId, LongSupplier submitter) {
        return submit(clusterId, submitter, false, () -> 0L);
    }

    /** 在相同集群锁内先识别已经受理的请求，再检查活动任务，保证重试返回原任务。 */
    public long submitIdempotent(long clusterId, LongSupplier existing, LongSupplier submitter) {
        return submit(clusterId, submitter, false, existing);
    }

    public long submitNodeTest(long clusterId, LongSupplier submitter) {
        return submit(clusterId, submitter, true, () -> 0L);
    }

    private long submit(long clusterId, LongSupplier submitter, boolean nodeTest, LongSupplier existing) {
        Long jobId = transactions.execute(status -> {
            clusters.findByIdForUpdate(clusterId)
                    .orElseThrow(() -> io.kubefactory.cluster.ClusterService.ResourceNotFoundException.cluster(clusterId));
            long accepted = existing.getAsLong();
            if (accepted > 0) return accepted;
            jobs.findFirstByClusterIdAndTypeInAndStatusInOrderByIdDesc(
                    clusterId, INSTALLER_TYPES, ACTIVE_STATUSES)
                    .ifPresent(job -> {
                        if (nodeTest && "node_test".equals(job.getType())) {
                            throw new io.kubefactory.ssh.NodeTestService.ActiveNodeTestException(job.getId());
                        }
                        throw new ActiveInstallerJobException(job.getType(), job.getId());
                    });
            return submitter.getAsLong();
        });
        if (jobId == null) throw new IllegalStateException("安装任务准入未返回任务 ID");
        return jobId;
    }

    public void requireConfigurationWritable(long clusterId, boolean installationLocked) {
        requireNoActiveInstallerJob(clusterId);
        if (installationLocked) {
            throw new ClusterConfigurationLockedException("安装成功后必须先完成远程重置，才能修改集群配置");
        }
    }

    /**
     * 组件配置在基础集群安装完成后仍可调整，但不能与安装、预检查或重置并发。
     */
    public void requireNoActiveInstallerJob(long clusterId) {
        transactions.executeWithoutResult(status -> {
            clusters.findByIdForUpdate(clusterId)
                    .orElseThrow(() -> new IllegalArgumentException("集群不存在: " + clusterId));
            jobs.findFirstByClusterIdAndTypeInAndStatusInOrderByIdDesc(
                    clusterId, INSTALLER_TYPES.stream().filter(type -> !"node_test".equals(type)).toList(), ACTIVE_STATUSES)
                    .ifPresent(job -> {
                        throw new ActiveInstallerJobException(job.getType(), job.getId());
                    });
        });
    }

}
