package io.kubefoundry.installer;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/** 只从本次计划实际使用的介质读取版本，不把目录名或前端常量当作版本。 */
@Component
public class PlannedComponentVersions {
    public record Version(String key, String component, String name, String version,
                          String kind, String reference, String source) { }

    public List<Version> resolve(InstallationSnapshotPayload snapshot, InstallPlan plan) {
        Map<String, Version> versions = new LinkedHashMap<>();
        versions.put("kubernetes", new Version("kubernetes", "kubernetes", "Kubernetes",
                snapshot.kubernetesVersion(), "binary", "kubelet", "安装配置"));
        for (InstallStep step : plan.steps()) {
            if ("16-install-containerd".equals(step.key())) {
                String architecture = snapshot.nodes().stream().filter(node -> node.roles().contains("control_plane"))
                        .findFirst().orElseThrow().architecture();
                if (architecture.equals("x86_64")) architecture = "amd64";
                if (architecture.equals("aarch64")) architecture = "arm64";
                final String arch = architecture;
                String directory = snapshot.runtimeSettings().values().stream()
                        .map(runtime -> runtime.paths().get("container_runtime")).filter(Objects::nonNull)
                        .findFirst().orElseThrow(() -> new IllegalArgumentException("缺少容器运行时介质目录"));
                Pattern filename = Pattern.compile("containerd-([0-9]+\\.[0-9]+\\.[0-9]+)-linux-" + arch + "\\.tar\\.gz");
                try (var files = Files.list(Path.of(directory))) {
                    List<Path> selected = files.filter(path -> filename.matcher(path.getFileName().toString()).matches()).toList();
                    if (selected.size() != 1 || !Files.isRegularFile(selected.get(0), LinkOption.NOFOLLOW_LINKS)) {
                        throw new IllegalArgumentException("无法唯一确定 containerd 离线介质版本");
                    }
                    String name = selected.get(0).getFileName().toString();
                    var matcher = filename.matcher(name);
                    matcher.matches();
                    versions.put("containerd", new Version("containerd", "containerd", "containerd",
                            matcher.group(1), "binary", "containerd", name));
                } catch (IOException exception) { throw new IllegalArgumentException("无法读取 containerd 介质版本"); }
            }
            for (InstallStep.Resource resource : step.resources()) {
                if (resource.localPath() == null || !"directory".equals(resource.kind())) continue;
                try (var files = Files.walk(resource.localPath())) {
                    for (Path file : files.sorted().toList()) {
                        if (Files.isSymbolicLink(file)) throw new IllegalArgumentException("版本介质不能包含符号链接");
                        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
                        String relative = resource.localPath().relativize(file).toString().replace('\\', '/');
                        if (relative.contains("templates/") || relative.contains("charts/")) continue;
                        if (file.toString().endsWith(".tgz")) readChartArchive(file, step, versions);
                        else if ((relative.endsWith(".yaml") || relative.endsWith(".yml")) && Files.size(file) <= 2_097_152) {
                            readYaml(Files.readString(file), relative, step, versions);
                        }
                    }
                } catch (IOException exception) { throw new IllegalArgumentException("无法读取组件版本介质: " + step.name()); }
            }
            if (step.componentGroupKey() != null && step.resources().stream().anyMatch(resource -> resource.localPath() != null)
                    && versions.values().stream().noneMatch(value -> step.componentGroupKey().equals(value.component()))) {
                throw new IllegalArgumentException("组件介质中没有可确认的版本: " + step.name());
            }
        }
        return List.copyOf(versions.values());
    }

    private void readChartArchive(Path path, InstallStep step, Map<String, Version> versions) throws IOException {
        // 仅读取根 Chart.yaml，不向文件系统解压，不执行 Helm 模板。
        try (InputStream input = new GZIPInputStream(Files.newInputStream(path))) {
            long total = 0;
            for (int count = 0; count < 10000; count++) {
                byte[] header = input.readNBytes(512);
                if (header.length == 0 || Arrays.equals(header, new byte[512])) return;
                if (header.length != 512) throw new IOException("截断的 Chart 文件");
                String name = new String(header, 0, 100, StandardCharsets.UTF_8).split("\0", 2)[0];
                String octal = new String(header, 124, 12, StandardCharsets.US_ASCII).replace("\0", "").trim();
                long size;
                try { size = Long.parseLong(octal.isEmpty() ? "0" : octal, 8); }
                catch (NumberFormatException exception) { throw new IOException("Chart 长度无效"); }
                total += size + 512;
                if (size < 0 || total > 268_435_456) throw new IOException("Chart 超出解析上限");
                if (name.matches("[^/]+/Chart\\.yaml") && size <= 131072 && (header[156] == 0 || header[156] == '0')) {
                    readYaml(new String(input.readNBytes((int) size), StandardCharsets.UTF_8),
                            path.getFileName() + "/Chart.yaml", step, versions);
                } else input.skipNBytes(size);
                input.skipNBytes((512 - size % 512) % 512);
            }
            throw new IOException("Chart 条目过多");
        }
    }

    private void readYaml(String content, String source, InstallStep step, Map<String, Version> versions) {
        LoaderOptions options = new LoaderOptions();
        options.setMaxAliasesForCollections(20);
        options.setNestingDepthLimit(50);
        options.setCodePointLimit(2_097_152);
        try {
            for (Object document : new Yaml(new SafeConstructor(options)).loadAll(content)) {
                if (source.endsWith("Chart.yaml") && document instanceof Map<?, ?> chart) {
                    String name = text(chart.get("name")), app = text(chart.get("appVersion")), version = text(chart.get("version"));
                    if (!name.isBlank() && !version.isBlank()) {
                        String key = step.key() + ":chart:" + name;
                        versions.putIfAbsent(key, new Version(key, component(step), name, app.isBlank() ? "未知" : app,
                                "helm", name + "-" + version, source));
                    }
                } else walk(document, source, step, versions);
            }
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException("无法解析组件版本清单: " + source);
        }
    }

    private void walk(Object value, String source, InstallStep step, Map<String, Version> versions) {
        if (value instanceof Map<?, ?> map) {
            if (map.get("image") instanceof String image) addImage(image, source, step, versions);
            if (map.get("repository") instanceof String repository && map.get("tag") != null) {
                String registry = text(map.get("registry"));
                addImage((registry.isBlank() ? "" : registry + "/") + repository + ":" + map.get("tag"), source, step, versions);
            }
            // Prometheus Operator CR 用 spec.version 声明产品版本，而非直接填写镜像。
            if (List.of("Prometheus", "Alertmanager").contains(text(map.get("kind"))) && map.get("spec") instanceof Map<?, ?> spec) {
                String name = text(map.get("kind")), version = text(spec.get("version"));
                if (!version.isBlank()) {
                    String key = step.key() + ":operator:" + name;
                    versions.putIfAbsent(key, new Version(key, component(step), name, version, "operator", name, source));
                }
            }
            map.values().forEach(child -> walk(child, source, step, versions));
        } else if (value instanceof List<?> list) list.forEach(child -> walk(child, source, step, versions));
    }

    private void addImage(String image, String source, InstallStep step, Map<String, Version> versions) {
        if (!image.matches("[A-Za-z0-9][A-Za-z0-9._:/@-]{0,499}")) return;
        String name = image.substring(image.lastIndexOf('/') + 1);
        int separator = name.indexOf('@');
        if (separator < 0) separator = name.indexOf(':');
        String version = separator < 0 ? "未知" : name.substring(separator + 1);
        if (separator >= 0) name = name.substring(0, separator);
        String key = step.key() + ":image:" + image;
        versions.putIfAbsent(key, new Version(key, component(step), name, version, "image", image, source));
    }
    private String component(InstallStep step) { return step.componentGroupKey() == null ? step.key() : step.componentGroupKey(); }
    private String text(Object value) { return value == null ? "" : String.valueOf(value); }
}
