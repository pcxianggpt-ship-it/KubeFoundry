package io.kubefactory.installer;

import io.kubefactory.cluster.Cluster;
import io.kubefactory.cluster.Node;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.stereotype.Component;

@Component
public class RuntimeEnvRenderer {

    public String render(Cluster cluster, List<Node> nodes, Node node) {
        return render(cluster, nodes, node, RuntimeSettingsFromDefaults.create(cluster, node));
    }

    public String render(Cluster cluster, List<Node> nodes, Node node, RuntimeSettings settings) {
        return render(cluster, nodes, node, settings, Map.of());
    }

    public String render(
            Cluster cluster,
            List<Node> nodes,
            Node node,
            RuntimeSettings settings,
            Map<String, String> additionalValues) {
        List<Node> normalizedNodes = InstallationNodes.normalize(nodes);
        Node primary = PrimaryControlPlaneSelector.select(normalizedNodes);
        Map<String, String> values = new TreeMap<>();
        values.put("KF_ARCH", value(node.getArchitecture(), "amd64"));
        values.put("KF_CLUSTER_NAME", cluster.getName());
        values.put("KF_CONTAINERD_ROOT", settings.containerdRoot());
        values.put("KF_DUAL_STACK", settings.dualStackEnabled() ? "Y" : "N");
        values.put("KF_ETCD_DATA_DIR", settings.etcdDataDir());
        values.put("KF_EXTERNAL_REGISTRIES", settings.externalRegistries().stream()
                .map(item -> item.address() + "\t" + item.skipVerify()
                        + (item.credentialRef().isEmpty() ? "" : "\ttrue"))
                .collect(java.util.stream.Collectors.joining("\n")));
        values.put("KF_INSTALL_MEDIA", settings.installMedia());
        values.put("KF_K8S_HOME", settings.k8sHome());
        values.put("KF_K8S_VERSION", cluster.getKubernetesVersion());
        values.put("KF_KUBECONFIG", "/etc/kubernetes/admin.conf");
        values.put("KF_KUBELET_ROOT", settings.kubeletRoot());
        values.put("KF_LOKI_RETENTION_DAYS", settings.envValue("loki_retention_days"));
        values.put("KF_MINIO_CPU_LIMIT", settings.envValue("minio_cpu_limit"));
        values.put("KF_MINIO_CPU_REQUEST", settings.envValue("minio_cpu_request"));
        values.put("KF_MINIO_MEMORY_LIMIT", settings.envValue("minio_memory_limit"));
        values.put("KF_MINIO_MEMORY_REQUEST", settings.envValue("minio_memory_request"));
        values.put("KF_MINIO_PVC_SIZE", settings.envValue("minio_pvc_size"));
        values.put("KF_RESET_COMPONENT_GROUPS", settings.envValue("reset_component_groups"));
        values.put("KF_RESET_HELM_RELEASE_CHECKSUMS", settings.envValue("reset_helm_release_checksums"));
        values.put("KF_NODE_HOSTNAME", node.getHostname());
        values.put("KF_NODE_IP", node.getIp());
        values.put("KF_NODE_ROLE", node.getRole());
        values.put("KF_NODE_ROLES", String.join(",", new java.util.TreeSet<>(node.getRoles())));
        values.put("KF_PRIMARY_CONTROL_HOSTNAME", primary == null ? "" : primary.getHostname());
        values.put("KF_PRIMARY_CONTROL_IP", primary == null ? "" : primary.getIp());
        Node registry = RegistryNodeSelector.select(nodes);
        values.put("KF_REGISTRY_HOSTNAME", registry == null
                ? registryHostname(cluster) : value(registry.getHostname(), "registry"));
        values.put("KF_REGISTRY_IP", registry == null
                ? value(cluster.getRegistryIp(), "") : value(registry.getIp(), value(cluster.getRegistryIp(), "")));
        values.put("KF_REGISTRY_PORT", Integer.toString(cluster.getRegistryPort() > 0
                ? cluster.getRegistryPort() : 5000));
        if (additionalValues != null) {
            additionalValues.forEach((key, item) -> {
                if (key != null && key.matches("KF_[A-Z0-9_]+")) values.put(key, value(item, ""));
            });
        }

        Map<String, String> compatibility = new TreeMap<>();
        compatibility.put("ARCH", "KF_ARCH");
        compatibility.put("CONTAINERD_ROOT", "KF_CONTAINERD_ROOT");
        compatibility.put("DUAL_STACK", "KF_DUAL_STACK");
        compatibility.put("ETCD_DATA_DIR", "KF_ETCD_DATA_DIR");
        compatibility.put("INSTALL_MEDIA", "KF_INSTALL_MEDIA");
        compatibility.put("K8S_HOME", "KF_K8S_HOME");
        compatibility.put("K8S_SOFT", "KF_K8S_HOME");
        compatibility.put("K8S_VERSION", "KF_K8S_VERSION");
        compatibility.put("KUBECONFIG", "KF_KUBECONFIG");
        compatibility.put("KUBELET_ROOT", "KF_KUBELET_ROOT");
        compatibility.put("PRIMARY_CONTROL_HOSTNAME", "KF_PRIMARY_CONTROL_HOSTNAME");
        compatibility.put("PRIMARY_CONTROL_IP", "KF_PRIMARY_CONTROL_IP");
        compatibility.put("REGISTRY_HOSTNAME", "KF_REGISTRY_HOSTNAME");
        compatibility.put("REGISTRY_IP", "KF_REGISTRY_IP");
        compatibility.put("REGISTRY_PORT", "KF_REGISTRY_PORT");

        StringBuilder output = new StringBuilder();
        output.append("#!/bin/bash\n\n")
                .append("log_info() { printf '\\033[0;34m[INFO]\\033[0m %s\\n' \"$*\"; }\n")
                .append("log_success() { printf '\\033[0;32m[SUCCESS]\\033[0m %s\\n' \"$*\"; }\n")
                .append("log_warn() { printf '\\033[0;33m[WARN]\\033[0m %s\\n' \"$*\"; }\n")
                .append("log_error() { printf '\\033[0;31m[ERROR]\\033[0m %s\\n' \"$*\" >&2; }\n")
                .append("log_substep() { printf '\\n\\033[0;36m==> %s\\033[0m\\n' \"$*\"; }\n")
                .append("log_separator() { printf '%s\\n' '============================================================'; }\n")
                .append("export -f log_info log_success log_warn log_error log_substep log_separator\n\n");
        values.forEach((key, item) -> output.append("export ").append(key).append('=')
                .append(shellQuote(item)).append('\n'));
        compatibility.forEach((key, source) -> output.append("export ").append(key)
                .append("=\"${").append(source).append("}\"\n"));
        return output.append('\n').toString();
    }

    public static String shellQuote(String value) {
        return "'" + (value == null ? "" : value).replace("'", "'\"'\"'") + "'";
    }

    /** Legacy fallback for existing persisted clusters; new runtime values come from registry-role nodes. */
    static String registryHostname(Cluster cluster) {
        return value(cluster.getRegistryHostname(), "registry");
    }

    private static String value(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static final class RuntimeSettingsFromDefaults {
        private static RuntimeSettings create(Cluster cluster, Node node) {
            String k8sHome = value(cluster.getKubernetesWorkDir(), "/data/k8s_install");
            String installMedia = "/root/kube-media";
            String architecture = value(node.getArchitecture(), "amd64");
            return new RuntimeSettings(
                    Map.ofEntries(
                            Map.entry("k8s_home", k8sHome),
                            Map.entry("install_media", installMedia),
                            Map.entry("arch", architecture),
                            Map.entry("repo_source", installMedia + "/01.rpm_package/k8srepo_kylinos_sp3_"
                                    + architecture + ".tar.gz"),
                            Map.entry("kubeadm_100y", installMedia + "/01.rpm_package/kubeadm-v"
                                    + value(cluster.getKubernetesVersion(), "") + "-100y-" + architecture),
                            Map.entry("container_runtime", installMedia + "/02.container_runtime"),
                            Map.entry("registry_install", installMedia + "/04.registry"),
                            Map.entry("flannel_config", installMedia + "/03.setup_file/kube-flannel.yml")),
                    Map.of(
                            "kubelet_root", k8sHome + "/kubelet_root",
                            "containerd_root", k8sHome + "/containerd_root",
                            "etcd_data_dir", k8sHome + "/etcd_root"),
                    Map.of("enable_ipv6_dual_stack", false));
        }
    }
}
