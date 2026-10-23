package io.kubefactory.installer;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ClusterRestoreSnapshotRepository extends JpaRepository<ClusterRestoreSnapshot, Long> {
    Optional<ClusterRestoreSnapshot> findByJobId(long jobId);
}
