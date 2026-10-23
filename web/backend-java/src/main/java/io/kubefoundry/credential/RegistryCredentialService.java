package io.kubefoundry.credential;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.kubefoundry.installer.ExternalRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RegistryCredentialService {
    private static final Set<String> REQUEST_KEYS = Set.of(
            "address", "skip_verify", "auth_enabled", "has_credentials", "username", "password");
    private final RegistryCredentialRepository credentials;
    private final ObjectProvider<AesGcmCredentialCipher> cipher;
    private final ObjectMapper mapper;

    public RegistryCredentialService(RegistryCredentialRepository credentials,
            ObjectProvider<AesGcmCredentialCipher> cipher, ObjectMapper mapper) {
        this.credentials = credentials;
        this.cipher = cipher;
        this.mapper = mapper;
    }

    /** Caller holds the cluster row lock and persists the returned bindings in the same transaction. */
    @Transactional
    public List<ExternalRegistry> updateBindings(long clusterId, List<Map<String, Object>> incoming,
            List<ExternalRegistry> current) {
        if (incoming.size() > 64) throw invalid();
        List<ExternalRegistry> result = new ArrayList<>();
        Set<String> authorities = new HashSet<>();
        for (Map<String, Object> entry : incoming) {
            if (entry == null || !REQUEST_KEYS.containsAll(entry.keySet())
                    || !(entry.get("address") instanceof String address)
                    || (entry.containsKey("skip_verify") && !(entry.get("skip_verify") instanceof Boolean))
                    || (entry.containsKey("auth_enabled") && !(entry.get("auth_enabled") instanceof Boolean))
                    || (entry.containsKey("has_credentials") && !(entry.get("has_credentials") instanceof Boolean))) {
                throw invalid();
            }
            ExternalRegistry registry = new ExternalRegistry(address, Boolean.TRUE.equals(entry.get("skip_verify")));
            if (!authorities.add(registry.authority())) throw new IllegalArgumentException("外部镜像仓库地址重复");
            ExternalRegistry previous = current.stream().filter(item -> item.address().equals(registry.address()))
                    .findFirst().orElse(null);
            if (previous == null && !entry.containsKey("auth_enabled")
                    && current.stream().anyMatch(item -> !item.credentialRef().isBlank())) {
                throw new IllegalArgumentException("认证仓库地址变化后必须重新输入凭据或显式关闭认证");
            }
            boolean enabled = entry.containsKey("auth_enabled") ? Boolean.TRUE.equals(entry.get("auth_enabled"))
                    : previous != null && !previous.credentialRef().isBlank();
            boolean supplied = entry.containsKey("username") || entry.containsKey("password");
            String reference = null;
            if (!enabled && supplied) throw new IllegalArgumentException("关闭仓库认证时不能提供用户名或密码");
            if (enabled) {
                if (supplied) {
                    if (!(entry.get("username") instanceof String username)
                            || !(entry.get("password") instanceof String password)) throw invalidCredentials();
                    validateCredentials(username, password);
                    reference = save(clusterId, registry.address(), username, password);
                } else if (previous != null && !previous.credentialRef().isBlank()) {
                    requireOwned(clusterId, previous);
                    reference = previous.credentialRef();
                } else {
                    throw new IllegalArgumentException("启用仓库认证必须同时提供用户名和密码");
                }
            }
            result.add(new ExternalRegistry(registry.address(), registry.skipVerify(), reference));
        }
        return List.copyOf(result);
    }

    private String save(long clusterId, String origin, String username, String password) {
        char[] plaintext = null;
        try {
            plaintext = mapper.writeValueAsString(Map.of("username", username, "password", password)).toCharArray();
            return credentials.save(new RegistryCredential(clusterId, origin, cipher.getObject().encrypt(plaintext))).getId();
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("无法保存仓库凭据");
        } finally {
            if (plaintext != null) Arrays.fill(plaintext, '\0');
        }
    }

    /** Creates a short-lived 0600 transfer file outside installation job directories. */
    @Transactional(readOnly = true)
    public Path createAuthenticationFile(long clusterId, List<ExternalRegistry> registries) throws IOException {
        List<ExternalRegistry> authenticated = registries.stream().filter(item -> !item.credentialRef().isBlank()).toList();
        if (authenticated.isEmpty()) return null;
        // Validate every binding before decrypting or materializing any secret.
        List<RegistryCredential> owned = authenticated.stream().map(item -> requireOwned(clusterId, item)).toList();
        Path directory = Files.createTempDirectory(Path.of("/tmp"), "kubefoundry-registry-auth-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path file = directory.resolve("authentication.tsv");
        try {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            try (var writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
                for (int index = 0; index < authenticated.size(); index++) {
                    char[] plaintext = cipher.getObject().decrypt(owned.get(index).encrypted());
                    byte[] basic = null;
                    try {
                        var data = mapper.readTree(new String(plaintext));
                        String username = data.path("username").asText("");
                        String password = data.path("password").asText("");
                        validateCredentials(username, password);
                        basic = (username + ":" + password).getBytes(StandardCharsets.UTF_8);
                        writer.write(authenticated.get(index).authority());
                        writer.write('\t');
                        writer.write(Base64.getEncoder().encodeToString(basic));
                        writer.write('\n');
                    } catch (JsonProcessingException exception) {
                        throw new IllegalStateException("仓库凭据无法读取");
                    } finally {
                        Arrays.fill(plaintext, '\0');
                        if (basic != null) Arrays.fill(basic, (byte) 0);
                    }
                }
            }
            return file;
        } catch (IOException | RuntimeException exception) {
            try { deleteAuthenticationFile(file); } catch (IOException cleanup) { exception.addSuppressed(cleanup); }
            throw exception;
        }
    }

    public static void deleteAuthenticationFile(Path file) throws IOException {
        if (file == null) return;
        Files.deleteIfExists(file);
        Files.deleteIfExists(file.getParent());
    }

    private RegistryCredential requireOwned(long clusterId, ExternalRegistry registry) {
        RegistryCredential credential = credentials.findById(registry.credentialRef())
                .orElseThrow(() -> new IllegalArgumentException("仓库凭据引用无效或不属于当前集群及仓库"));
        if (credential.getClusterId() != clusterId || !credential.getNormalizedOrigin().equals(registry.address())) {
            throw new IllegalArgumentException("仓库凭据引用无效或不属于当前集群及仓库");
        }
        return credential;
    }

    private static void validateCredentials(String username, String password) {
        if (username.isBlank() || password.isBlank() || username.length() > 256 || password.length() > 1024
                || username.contains(":")
                || username.codePoints().anyMatch(RegistryCredentialService::isControl)
                || password.codePoints().anyMatch(RegistryCredentialService::isControl)) throw invalidCredentials();
    }

    private static boolean isControl(int value) {
        int type = Character.getType(value);
        return Character.isISOControl(value) || type == Character.FORMAT
                || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR;
    }

    private static IllegalArgumentException invalidCredentials() {
        return new IllegalArgumentException("仓库用户名和密码必须同时提供且非空，不能包含控制符，用户名不能包含冒号");
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("外部镜像仓库配置字段或类型无效");
    }
}
