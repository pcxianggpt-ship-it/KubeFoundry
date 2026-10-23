package io.kubefoundry.credential;

import org.springframework.data.jpa.repository.JpaRepository;

public interface RegistryCredentialRepository extends JpaRepository<RegistryCredential, String> { }
