package io.kubefoundry.installer;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.kubefoundry.cluster.Cluster;
import io.kubefoundry.cluster.ClusterRepository;
import io.kubefoundry.cluster.ClusterService.ClusterConfigurationLockedException;
import io.kubefoundry.cluster.ClusterService.ResourceNotFoundException;
import io.kubefoundry.cluster.Node;
import io.kubefoundry.credential.RegistryCredentialService;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ClusterSettingsService {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final ClusterRepository clusters;
    private final ClusterSettingRepository settings;
    private final AppSettingRepository appSettings;
    private final ObjectMapper objectMapper;
    private final String appDirectory;
    private final InstallerAdmission admission;
    private final RegistryCredentialService registryCredentials;

    public ClusterSettingsService(
            ClusterRepository clusters,
            ClusterSettingRepository settings,
            AppSettingRepository appSettings,
            ObjectMapper objectMapper,
            @Value("${kubefoundry.app-dir}") String appDirectory,
            InstallerAdmission admission,
            RegistryCredentialService registryCredentials) {
        this.clusters = clusters;
        this.settings = settings;
        this.appSettings = appSettings;
        this.objectMapper = objectMapper;
        this.appDirectory = java.nio.file.Path.of(appDirectory).toAbsolutePath().normalize().toString();
        this.admission = admission;
        this.registryCredentials = registryCredentials;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getGlobalSettings() {
        return publicSettings(globalSettings());
    }

    @Transactional
    public Map<String, Object> updateGlobalSettings(Map<String, Object> incoming) {
        validateIncoming(incoming);
        if (group(incoming, "advanced").containsKey("external_registries")) {
            anonymousRegistries(group(incoming, "advanced").get("external_registries"), true);
        }
        saveAppSettings(incoming);
        return publicSettings(globalSettings());
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getClusterSettings(long clusterId) {
        requireCluster(clusterId);
        return publicSettings(mergedSettings(clusterId));
    }

    @Transactional
    public Map<String, Object> updateClusterSettings(long clusterId, Map<String, Object> incoming) {
        Cluster cluster = clusters.findByIdForUpdate(clusterId)
                .orElseThrow(() -> ResourceNotFoundException.cluster(clusterId));
        admission.requireConfigurationWritable(clusterId, cluster.isInstallationLocked());
        if (incoming == null) return publicSettings(mergedSettings(clusterId));
        validateIncoming(incoming);
        for (Map.Entry<String, Object> entry : incoming.entrySet()) {
            Map<String, Object> permitted = permittedGroup(entry.getKey(), (Map<?, ?>) entry.getValue());
            if ("advanced".equals(entry.getKey())) {
                List<ExternalRegistry> current = externalRegistries(clusterId);
                if (permitted.containsKey("external_registries")) {
                    Map<?, ?> rawAdvanced = (Map<?, ?>) entry.getValue();
                    for (Object rawEntry : (List<?>) rawAdvanced.get("external_registries")) {
                        Map<?, ?> row = (Map<?, ?>) rawEntry;
                        if (Boolean.TRUE.equals(row.get("auth_enabled"))) {
                            String origin = new ExternalRegistry((String) row.get("address"), false).address();
                            if (current.stream().noneMatch(item -> item.address().equals(origin)
                                    && !item.credentialRef().isBlank())) {
                                throw new IllegalArgumentException("启用仓库认证必须通过集群配置接口完成");
                            }
                        }
                    }
                    List<ExternalRegistry> proposed = ExternalRegistry.parse(permitted.get("external_registries"));
                    if (current.stream().anyMatch(item -> !item.credentialRef().isBlank()
                            && proposed.stream().noneMatch(next -> next.address().equals(item.address())))) {
                        throw new IllegalArgumentException("认证仓库地址修改或删除必须通过集群配置接口完成");
                    }
                    List<ExternalRegistry> retained = proposed.stream().map(item -> current.stream()
                            .filter(previous -> previous.address().equals(item.address())).findFirst()
                            .map(previous -> new ExternalRegistry(item.address(), item.skipVerify(), previous.credentialRef()))
                            .orElse(item)).toList();
                    permitted.put("external_registries", ExternalRegistry.configuration(retained));
                } else if (settings.findByClusterIdAndKey(clusterId, "advanced")
                        .map(stored -> decode(stored.getValue()) instanceof Map<?, ?> raw
                                && raw.containsKey("external_registries")).orElse(false)) {
                    permitted.put("external_registries", ExternalRegistry.configuration(current));
                }
            }
            String serialized = serialize(permitted);
            ClusterSetting setting = settings.findByClusterIdAndKey(clusterId, entry.getKey())
                    .orElseGet(() -> new ClusterSetting(cluster, entry.getKey(), serialized));
            setting.updateValue(serialized);
            settings.save(setting);
        }
        settings.flush();
        return publicSettings(mergedSettings(clusterId));
    }

    /** Internal projection: UUID references are available only to installers and snapshots. */
    @Transactional(readOnly = true)
    public List<ExternalRegistry> externalRegistries(long clusterId) {
        return ExternalRegistry.parse(group(mergedSettings(clusterId), "advanced")
                .getOrDefault("external_registries", List.of()));
    }

    @Transactional
    public void updateExternalRegistries(long clusterId, List<Map<String, Object>> incoming) {
        Cluster cluster = clusters.findByIdForUpdate(clusterId)
                .orElseThrow(() -> ResourceNotFoundException.cluster(clusterId));
        admission.requireConfigurationWritable(clusterId, cluster.isInstallationLocked());
        Map<String, Object> advanced = group(mergedSettings(clusterId), "advanced");
        List<ExternalRegistry> updated = registryCredentials.updateBindings(clusterId, incoming, externalRegistries(clusterId));
        advanced.put("external_registries", ExternalRegistry.configuration(updated));
        String serialized = serialize(advanced);
        ClusterSetting setting = settings.findByClusterIdAndKey(clusterId, "advanced")
                .orElseGet(() -> new ClusterSetting(cluster, "advanced", serialized));
        setting.updateValue(serialized);
        settings.saveAndFlush(setting);
    }

    @Transactional(readOnly = true)
    public RuntimeSettings runtimeSettings(Cluster cluster, Node node) {
        Map<String, Object> merged = mergedSettings(cluster.getId());
        Map<String, String> paths = stringMap(group(merged, "paths"));
        Map<String, String> env = stringMap(group(merged, "env"));
        Map<String, Object> advanced = group(merged, "advanced");

        // Kubernetes 工作目录由集群配置统一管理。旧版 paths.k8s_home 设置仅用于
        // 兼容读取，不能覆盖当前集群保存的 kubernetes_work_dir。
        paths.put("k8s_home", value(cluster.getKubernetesWorkDir(), "/data/k8s_install"));
        String arch = value(node.getArchitecture(), paths.getOrDefault("arch", "amd64"));
        paths.put("arch", arch);
        Map<String, String> variables = new LinkedHashMap<>(paths);
        variables.put("k8s_version", value(cluster.getKubernetesVersion(), ""));
        variables.put("arch", arch);
        expandInPlace(paths, variables);
        variables.putAll(paths);

        // Python compatibility: historical UI stored kubelet/etcd roots under
        // paths. Prefer env, but honor those path overrides if env is absent.
        copyLegacyEnv(paths, env, "kubelet_root");
        copyLegacyEnv(paths, env, "containerd_root");
        copyLegacyEnv(paths, env, "etcd_data_dir");
        expandInPlace(env, variables);
        return new RuntimeSettings(paths, env, advanced);
    }

    private Cluster requireCluster(long clusterId) {
        return clusters.findById(clusterId)
                .orElseThrow(() -> ResourceNotFoundException.cluster(clusterId));
    }

    private Map<String, Object> mergedSettings(long clusterId) {
        Map<String, Object> result = globalSettings();
        for (ClusterSetting setting : settings.findByClusterIdOrderByKey(clusterId)) {
            mergeStoredSetting(result, setting.getKey(), decode(setting.getValue()), true);
        }
        return result;
    }

    private Map<String, Object> globalSettings() {
        Map<String, Object> result = defaults();
        for (AppSetting setting : appSettings.findAllByOrderByKeyAsc()) {
            mergeStoredSetting(result, setting.getKey(), decode(setting.getValue()), false);
        }
        return result;
    }

    private void saveAppSettings(Map<String, Object> incoming) {
        for (Map.Entry<String, Object> entry : incoming.entrySet()) {
            String serialized = serialize(permittedGroup(entry.getKey(), (Map<?, ?>) entry.getValue()));
            AppSetting setting = appSettings.findById(entry.getKey())
                    .orElseGet(() -> new AppSetting(entry.getKey(), serialized));
            setting.updateValue(serialized);
            appSettings.save(setting);
        }
        appSettings.flush();
    }

    private void mergeStoredSetting(Map<String, Object> target, String key, Object value, boolean clusterScoped) {
        if (!allowedGroups().contains(key) || !(value instanceof Map<?, ?> raw)) return;
        Map<String, Object> permitted;
        try {
            permitted = permittedGroup(key, raw, true);
            if (!clusterScoped && permitted.containsKey("external_registries")) {
                List<ExternalRegistry> registries = ExternalRegistry.parse(permitted.get("external_registries"));
                if (registries.stream().anyMatch(item -> !item.credentialRef().isBlank())) {
                    permitted.remove("external_registries");
                }
            }
        } catch (IllegalArgumentException ignored) {
            return;
        }
        if (permitted.isEmpty()) return;
        Map<String, Object> merged = group(target, key);
        merged.putAll(permitted);
        target.put(key, merged);
    }

    private static void validateIncoming(Map<String, Object> incoming) {
        if (incoming == null) throw new IllegalArgumentException("设置内容不能为空");
        for (Map.Entry<String, Object> entry : incoming.entrySet()) {
            String key = entry.getKey();
            rejectSensitiveKey(key);
            rejectSensitiveKeys(entry.getValue());
            if (!allowedGroups().contains(key)) {
                throw new IllegalArgumentException("不允许的设置项: " + key);
            }
            if (!(entry.getValue() instanceof Map<?, ?> raw)) {
                throw new IllegalArgumentException("设置分组必须是对象: " + key);
            }
            Map<String, Object> permitted = permittedGroup(key, raw);
            if (permitted.size() != raw.size()) {
                throw new IllegalArgumentException("设置包含未知或无效子项: " + key);
            }
        }
    }

    private static Map<String, Object> permittedGroup(String group, Map<?, ?> raw) {
        return permittedGroup(group, raw, false);
    }

    private static Map<String, Object> permittedGroup(String group, Map<?, ?> raw, boolean stored) {
        Map<String, Object> permitted = new LinkedHashMap<>();
        Set<String> allowed = allowedKeys(group);
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (!(entry.getKey() instanceof String key)) continue;
            rejectSensitiveKey(key);
            if (!allowed.contains(key)) continue;
            Object value = entry.getValue();
            if ("advanced".equals(group) && "external_registries".equals(key)) {
                permitted.put(key, ExternalRegistry.configuration(stored ? ExternalRegistry.parse(value)
                        : anonymousRegistries(value, false)));
                continue;
            }
            boolean valid = "advanced".equals(group)
                    ? value instanceof Boolean
                    : value instanceof String;
            if (valid) permitted.put(key, value);
        }
        return permitted;
    }

    private static Set<String> allowedGroups() {
        return Set.of("paths", "env", "advanced");
    }

    private static List<ExternalRegistry> anonymousRegistries(Object value, boolean global) {
        if (!(value instanceof List<?> entries)) throw new IllegalArgumentException("外部镜像仓库必须是数组");
        List<Map<String, Object>> result = new java.util.ArrayList<>();
        for (Object item : entries) {
            if (!(item instanceof Map<?, ?> entry)
                    || !Set.of("address", "skip_verify", "auth_enabled", "has_credentials").containsAll(entry.keySet())
                    || (entry.containsKey("auth_enabled") && !(entry.get("auth_enabled") instanceof Boolean))
                    || (entry.containsKey("has_credentials") && !(entry.get("has_credentials") instanceof Boolean))
                    || (global && (Boolean.TRUE.equals(entry.get("auth_enabled"))
                            || Boolean.TRUE.equals(entry.get("has_credentials"))))) {
                throw new IllegalArgumentException("通用设置仅接受仓库地址和 TLS 配置，认证必须通过集群配置接口管理");
            }
            Map<String, Object> registry = new LinkedHashMap<>();
            registry.put("address", entry.get("address"));
            if (entry.containsKey("skip_verify")) registry.put("skip_verify", entry.get("skip_verify"));
            result.add(registry);
        }
        return ExternalRegistry.parse(result);
    }

    private static Set<String> allowedKeys(String group) {
        return switch (group) {
            case "paths" -> Set.of("k8s_home", "install_media", "arch", "repo_source",
                    "kubeadm_100y", "container_runtime", "registry_install", "flannel_config");
            case "env" -> Set.of("kubelet_root", "containerd_root", "etcd_data_dir");
            case "advanced" -> Set.of("enable_ipv6_dual_stack", "external_registries");
            default -> Set.of();
        };
    }

    private static void rejectSensitiveKey(String key) {
        if ("has_credentials".equals(key)) return;
        String value = key == null ? "" : key.toLowerCase(java.util.Locale.ROOT);
        for (String forbidden : Set.of("password", "passphrase", "private_key", "secret", "token", "credential")) {
            if (value.contains(forbidden)) {
                throw new IllegalArgumentException("不允许敏感设置项: " + forbidden);
            }
        }
    }

    private static void rejectSensitiveKeys(Object value) {
        if (value instanceof java.util.List<?> list) {
            list.forEach(ClusterSettingsService::rejectSensitiveKeys);
            return;
        }
        if (!(value instanceof Map<?, ?> map)) return;
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() instanceof String key) rejectSensitiveKey(key);
            rejectSensitiveKeys(entry.getValue());
        }
    }

    private Map<String, Object> defaults() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("paths", new LinkedHashMap<>(Map.ofEntries(
                Map.entry("k8s_home", "/data/k8s_install"),
                Map.entry("install_media", java.nio.file.Path.of(appDirectory, "kube-media").toString()),
                Map.entry("arch", "amd64"),
                Map.entry("repo_source", "${install_media}/01.rpm_package/k8srepo_kylinos_sp3_${arch}.tar.gz"),
                Map.entry("kubeadm_100y", "${install_media}/01.rpm_package/kubeadm-v${k8s_version}-100y-${arch}"),
                Map.entry("container_runtime", "${install_media}/02.container_runtime"),
                Map.entry("registry_install", "${install_media}/04.registry"),
                Map.entry("flannel_config", "${install_media}/03.setup_file/kube-flannel.yml"))));
        result.put("env", new LinkedHashMap<>(Map.of(
                "kubelet_root", "${k8s_home}/kubelet_root",
                "containerd_root", "${k8s_home}/containerd_root",
                "etcd_data_dir", "${k8s_home}/etcd_root")));
        result.put("advanced", new LinkedHashMap<>(Map.of(
                "enable_ipv6_dual_stack", false)));
        return result;
    }

    private static Map<String, Object> publicSettings(Map<String, Object> settings) {
        Map<String, Object> result = new LinkedHashMap<>(settings);
        Map<String, Object> paths = group(result, "paths");
        Map<String, String> env = stringMap(group(result, "env"));
        Map<String, String> variables = stringMap(paths);
        expandInPlace(env, variables);
        result.put("paths", paths);
        result.put("env", new LinkedHashMap<>(env));
        Map<String, Object> advanced = group(result, "advanced");
        if (advanced.containsKey("external_registries")) {
            advanced.put("external_registries", ExternalRegistry.publicConfiguration(
                    ExternalRegistry.parse(advanced.get("external_registries"))));
        }
        result.put("advanced", advanced);
        return result;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> group(Map<String, Object> data, String key) {
        Object value = data.get(key);
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            map.forEach((itemKey, itemValue) -> {
                if (itemKey != null) result.put(itemKey.toString(), itemValue);
            });
            return result;
        }
        return new LinkedHashMap<>();
    }

    private static Map<String, String> stringMap(Map<String, Object> data) {
        Map<String, String> result = new LinkedHashMap<>();
        data.forEach((key, value) -> {
            if (value != null) result.put(key, value.toString());
        });
        return result;
    }

    private Object decode(String value) {
        if (value == null || value.isBlank()) return "";
        try {
            return objectMapper.readValue(value, MAP_TYPE);
        } catch (JsonProcessingException ignored) {
            return value;
        }
    }

    private String serialize(Object value) {
        if (value == null) return "";
        if (value instanceof String text) return text;
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("设置内容无法序列化");
        }
    }

    private static void copyLegacyEnv(
            Map<String, String> paths, Map<String, String> env, String key) {
        if (!env.containsKey(key) && paths.containsKey(key)) {
            env.put(key, paths.get(key));
        }
    }

    private static void expandInPlace(Map<String, String> data, Map<String, String> variables) {
        for (int pass = 0; pass < 3; pass++) {
            data.replaceAll((key, value) -> expand(value, variables));
            variables.putAll(data);
        }
    }

    private static String expand(String value, Map<String, String> variables) {
        if (value == null) return "";
        String result = value;
        for (Map.Entry<String, String> entry : variables.entrySet()) {
            result = result.replace("${" + entry.getKey() + "}", value(entry.getValue(), ""));
        }
        return result;
    }

    private static String value(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
