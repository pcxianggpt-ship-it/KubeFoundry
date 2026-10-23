package io.kubefactory.cluster;

import io.kubefactory.installer.ComponentMediaService;
import io.kubefactory.installer.InstallStep;
import io.kubefactory.installer.PlannedComponentVersions;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/** 配置页展示安装介质的产品版本，和安装后的实际版本验证分别呈现。 */
@Service
public class ComponentCatalogVersions {
    private record Source(String component, String group, String step, String name) { }
    private static final List<Source> SOURCES = List.of(
            new Source("kubemate_ui", "kubemate", "31-install-kubemate-ui", "kubemate"),
            new Source("nfs_provisioner", "nfs", "32-install-nfs", "nfs-subdir-external-provisioner"),
            new Source("traefik", "traefik", "36-install-traefik", "traefik"),
            new Source("minio", "storage_observability", "49-install-minio", "minio"),
            new Source("loki", "storage_observability", "35-install-loki", "loki"),
            new Source("alloy", "storage_observability", "48-install-alloy", "alloy"),
            new Source("prometheus", "prometheus", "38-install-prometheus", "prometheus"),
            new Source("metrics_server", "prometheus", "38-install-prometheus", "metrics-server"),
            new Source("redis_sentinel", "redis_sentinel", "43-install-redis-sentinel", "redis"));

    private final ComponentMediaService media;
    private final PlannedComponentVersions versions;

    public ComponentCatalogVersions(ComponentMediaService media, PlannedComponentVersions versions) {
        this.media = media;
        this.versions = versions;
    }

    public Map<String, String> resolve(String kubernetesVersion) {
        Map<String, String> result = new LinkedHashMap<>();
        Map<String, List<PlannedComponentVersions.Version>> parsed = new LinkedHashMap<>();
        for (Source source : SOURCES) {
            List<PlannedComponentVersions.Version> rows = parsed.computeIfAbsent(source.step(), key -> {
                try {
                    var resource = media.componentResource(kubernetesVersion, source.group(), source.step());
                    var step = InstallStep.componentScript(source.step(), source.component(), "control_plane",
                            null, source.group(), "serial", 1, true, "").withResources(List.of(resource));
                    return versions.resolveMedia(step);
                } catch (IllegalArgumentException exception) {
                    // 介质未准备好时仍允许配置；不能用目录名或其他组件版本冒充产品版本。
                    return List.of();
                }
            });
            List<String> values = rows.stream().filter(row -> row.name().equalsIgnoreCase(source.name()))
                    .map(PlannedComponentVersions.Version::version)
                    .filter(value -> !value.isBlank() && !value.equals("未知") && !value.startsWith("sha256:"))
                    .map(value -> value.replaceFirst("^v(?=[0-9])", "")).distinct().toList();
            if (values.size() == 1) result.put(source.component(), values.get(0));
        }
        return Map.copyOf(result);
    }
}
