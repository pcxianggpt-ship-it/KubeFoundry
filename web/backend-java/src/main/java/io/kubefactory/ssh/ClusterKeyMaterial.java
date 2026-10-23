package io.kubefactory.ssh;

import java.security.KeyPair;

public record ClusterKeyMaterial(String authorizedKey, KeyPair keyPair) {
}
