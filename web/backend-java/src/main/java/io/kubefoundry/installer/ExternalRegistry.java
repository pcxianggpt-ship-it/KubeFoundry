package io.kubefoundry.installer;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.net.URI;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** A direct, credential-free registry origin. The authority is also its certs.d namespace. */
public record ExternalRegistry(String address, @JsonProperty("skip_verify") boolean skipVerify) {

    public ExternalRegistry {
        address = normalizeAddress(address);
        if (address.startsWith("http://") && skipVerify) {
            throw new IllegalArgumentException("HTTP 仓库不支持跳过证书校验");
        }
    }

    public String authority() {
        return address.substring(address.indexOf("://") + 3);
    }

    public static List<ExternalRegistry> parse(Object value) {
        if (!(value instanceof List<?> entries) || entries.size() > 64) {
            throw new IllegalArgumentException("外部镜像仓库必须是数组且最多包含 64 项");
        }
        List<ExternalRegistry> result = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Object item : entries) {
            ExternalRegistry registry;
            if (item instanceof ExternalRegistry existing) {
                registry = existing;
            } else if (item instanceof Map<?, ?> entry
                    && entry.keySet().stream().allMatch(Set.of("address", "skip_verify")::contains)
                    && entry.get("address") instanceof String address
                    && (!entry.containsKey("skip_verify") || entry.get("skip_verify") instanceof Boolean)) {
                registry = new ExternalRegistry(address, Boolean.TRUE.equals(entry.get("skip_verify")));
            } else {
                throw new IllegalArgumentException("外部镜像仓库仅支持 address 和布尔值 skip_verify");
            }
            if (!seen.add(registry.authority())) {
                throw new IllegalArgumentException("外部镜像仓库地址重复: " + registry.authority());
            }
            result.add(registry);
        }
        return List.copyOf(result);
    }

    public static List<Map<String, Object>> configuration(List<ExternalRegistry> registries) {
        return registries.stream().map(item -> Map.<String, Object>of(
                "address", item.address(), "skip_verify", item.skipVerify())).toList();
    }

    private static String normalizeAddress(String value) {
        if (value == null || value.isBlank() || !value.equals(value.trim())
                || !value.matches("[-A-Za-z0-9.:/\\[\\]]+")) {
            throw invalidAddress();
        }
        try {
            URI uri = new URI(value);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            String host = uri.getHost();
            if (!Set.of("http", "https").contains(scheme) || host == null
                    || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || (uri.getRawPath() != null && !uri.getRawPath().isEmpty())
                    || uri.getPort() == 0 || uri.getPort() > 65535
                    || uri.getRawAuthority().endsWith(":")) {
                throw invalidAddress();
            }
            host = host.toLowerCase(Locale.ROOT);
            if (host.startsWith("[")) {
                if (!host.matches("\\[[0-9a-f:]+\\]")) throw invalidAddress();
                // URI 已验证 IPv6 语法；这里只解析数值地址，不进行 DNS 查询。
                InetAddress.getByName(host.substring(1, host.length() - 1));
                // certs.d 按镜像引用中的 host namespace 查找，保留 IPv6 的压缩写法。
            } else {
                if (host.length() > 253 || !host.matches("[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?")
                        || List.of(host.split("\\.", -1)).stream().anyMatch(label ->
                                label.isEmpty() || label.length() > 63 || label.startsWith("-") || label.endsWith("-"))) {
                    throw invalidAddress();
                }
                if (host.matches("[0-9.]+") && (host.split("\\.", -1).length != 4
                        || List.of(host.split("\\.", -1)).stream().anyMatch(part ->
                                part.length() > 3 || Integer.parseInt(part) > 255))) {
                    throw invalidAddress();
                }
                if (host.matches("[0-9.]+")) {
                    host = java.util.Arrays.stream(host.split("\\."))
                            .map(part -> Integer.toString(Integer.parseInt(part)))
                            .collect(java.util.stream.Collectors.joining("."));
                }
            }
            int port = uri.getPort();
            // 显式端口属于 containerd 镜像引用的 namespace，默认端口也不能省略。
            return scheme + "://" + host + (port == -1 ? "" : ":" + port);
        } catch (URISyntaxException | UnknownHostException exception) {
            throw invalidAddress();
        }
    }

    private static IllegalArgumentException invalidAddress() {
        return new IllegalArgumentException("外部镜像仓库地址必须为 http:// 或 https:// 加主机名及可选端口，不能包含路径、凭据或其他参数");
    }
}
