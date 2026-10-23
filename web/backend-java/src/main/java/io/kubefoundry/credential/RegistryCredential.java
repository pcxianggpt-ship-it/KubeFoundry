package io.kubefoundry.credential;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import java.util.UUID;

/** Immutable credential versions remain available to historical installation snapshots. */
@Entity
@Table(name = "registry_credentials")
public class RegistryCredential {
    @Id
    @Column(length = 36, updatable = false)
    private String id;

    @Column(name = "cluster_id", nullable = false, updatable = false)
    private long clusterId;

    @Column(name = "normalized_origin", nullable = false, length = 320, updatable = false)
    private String normalizedOrigin;

    @Lob
    @Column(nullable = false, updatable = false)
    private String ciphertext;

    @Column(nullable = false, length = 64, updatable = false)
    private String iv;

    @Column(nullable = false, updatable = false)
    private int version;

    protected RegistryCredential() { }

    RegistryCredential(long clusterId, String normalizedOrigin, EncryptedCredential encrypted) {
        this.id = UUID.randomUUID().toString();
        this.clusterId = clusterId;
        this.normalizedOrigin = normalizedOrigin;
        this.ciphertext = encrypted.ciphertext();
        this.iv = encrypted.iv();
        this.version = encrypted.version();
    }

    public String getId() { return id; }
    public long getClusterId() { return clusterId; }
    public String getNormalizedOrigin() { return normalizedOrigin; }
    EncryptedCredential encrypted() { return new EncryptedCredential(ciphertext, iv, version); }
}
