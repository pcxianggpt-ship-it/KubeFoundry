package io.kubefactory.installer;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface EtcdSnapshotImportRepository extends JpaRepository<EtcdSnapshotImport, String> {
    List<EtcdSnapshotImport> findByClusterIdOrderByCreatedAtDesc(long clusterId);
    List<EtcdSnapshotImport> findByStatusIn(List<String> statuses);
    List<EtcdSnapshotImport> findByCleanupPendingTrue();
}
