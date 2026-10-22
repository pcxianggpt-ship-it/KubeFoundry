package io.kubefoundry.installer;

import org.springframework.data.jpa.repository.JpaRepository;

public interface InstallConfirmationRepository extends JpaRepository<InstallConfirmation, String> {
    java.util.Optional<InstallConfirmation> findByJobId(long jobId);
    @org.springframework.transaction.annotation.Transactional
    long deleteByExpiresAtBeforeAndJobIdIsNull(java.time.LocalDateTime expiry);
}
