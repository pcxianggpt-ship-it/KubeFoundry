package io.kubefoundry.installer;

import com.fasterxml.jackson.databind.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.util.*;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/** 只读取固定 ConfigMap 和 Node 的必要字段，不反序列化或记录 Secret。 */
@Component
public class KubernetesSnapshotIdentity {
    private final ObjectMapper mapper;
    KubernetesSnapshotIdentity(ObjectMapper mapper) { this.mapper = mapper; }

    void verify(String clusterInfo, String kubeadm, String nodeList, String certificate,
            InstallationSnapshotPayload snapshot) throws Exception {
        String kubeconfig = configMap(value(clusterInfo, "/registry/configmaps/kube-public/cluster-info")).get("kubeconfig");
        String configuration = configMap(value(kubeadm, "/registry/configmaps/kube-system/kubeadm-config")).get("ClusterConfiguration");
        if (kubeconfig == null || configuration == null) throw new IllegalArgumentException("快照缺少原集群身份配置");
        Map<?, ?> config = yaml(configuration);
        if (!("v" + snapshot.kubernetesVersion()).equals(String.valueOf(config.get("kubernetesVersion")))) {
            throw new IllegalArgumentException("快照中的 Kubernetes 版本与原安装版本不一致");
        }
        Map<?, ?> client = yaml(kubeconfig);
        Object clusters = client.get("clusters");
        if (!(clusters instanceof List<?> list) || list.size() != 1
                || !(list.get(0) instanceof Map<?, ?> entry) || !(entry.get("cluster") instanceof Map<?, ?> data)
                || !(data.get("certificate-authority-data") instanceof String ca)) {
            throw new IllegalArgumentException("快照缺少可核对的集群 CA");
        }
        if (!Arrays.equals(certificateHash(Base64.getDecoder().decode(ca)),
                certificateHash(Base64.getDecoder().decode(certificate)))) {
            throw new IllegalArgumentException("快照 CA 与原集群不一致，禁止跨集群恢复");
        }
        Map<String, String> observed = new TreeMap<>();
        for (JsonNode kv : mapper.readTree(nodeList).path("kvs")) {
            String key = new String(Base64.getDecoder().decode(kv.path("key").asText()), StandardCharsets.UTF_8);
            if (!key.startsWith("/registry/minions/")) throw new IllegalArgumentException("快照节点键无效");
            String name = key.substring("/registry/minions/".length());
            byte[] node = Base64.getDecoder().decode(kv.path("value").asText());
            String ip = internalIp(node);
            if (observed.put(name, ip) != null) throw new IllegalArgumentException("快照节点重复");
        }
        Map<String, String> expected = new TreeMap<>();
        snapshot.nodes().stream().filter(node -> node.roles().contains("control_plane") || node.roles().contains("worker"))
                .forEach(node -> expected.put(node.hostname(), node.ip()));
        if (!expected.equals(observed)) throw new IllegalArgumentException("快照节点及 IP 与原拓扑不一致");
    }

    private byte[] value(String json, String expectedKey) throws IOException {
        JsonNode values = mapper.readTree(json).path("kvs");
        if (!values.isArray() || values.size() != 1) throw new IllegalArgumentException("快照缺少唯一身份配置");
        if (!expectedKey.equals(new String(Base64.getDecoder().decode(values.get(0).path("key").asText()), StandardCharsets.UTF_8))) {
            throw new IllegalArgumentException("快照身份配置键不匹配");
        }
        return Base64.getDecoder().decode(values.get(0).path("value").asText());
    }
    private Map<String, String> configMap(byte[] bytes) throws IOException {
        Map<String, String> result = new HashMap<>();
        if (bytes.length > 0 && bytes[0] == '{') {
            mapper.readTree(bytes).path("data").fields().forEachRemaining(entry -> result.put(entry.getKey(), entry.getValue().asText()));
        } else {
            for (byte[] entry : fields(raw(bytes, "ConfigMap")).getOrDefault(2, List.of())) {
                var parts = fields(entry);
                String key = string(one(parts, 1)), value = string(one(parts, 2));
                if (result.put(key, value) != null) throw new IllegalArgumentException("快照配置含重复字段");
            }
        }
        return result;
    }
    private String internalIp(byte[] bytes) throws IOException {
        if (bytes.length > 0 && bytes[0] == '{') {
            for (JsonNode address : mapper.readTree(bytes).path("status").path("addresses")) {
                if (address.path("type").asText().equals("InternalIP")) return address.path("address").asText();
            }
        } else {
            var status = fields(one(fields(raw(bytes, "Node")), 3));
            for (byte[] address : status.getOrDefault(5, List.of())) {
                var entry = fields(address);
                if (string(one(entry, 1)).equals("InternalIP")) return string(one(entry, 2));
            }
        }
        throw new IllegalArgumentException("快照节点缺少 InternalIP");
    }

    // Kubernetes v1.30 的 Unknown.raw=2、ConfigMap.data=2、Node.status=3、NodeStatus.addresses=5。
    // 依据 kubernetes/api 与 apimachinery v0.30.14 generated.proto；只支持无压缩的受管存储编码。
    private byte[] raw(byte[] bytes, String kind) throws IOException {
        if (bytes.length < 4 || bytes[0] != 'k' || bytes[1] != '8' || bytes[2] != 's' || bytes[3] != 0) {
            throw new IllegalArgumentException("不支持的快照对象编码或加密存储");
        }
        var envelope = fields(Arrays.copyOfRange(bytes, 4, bytes.length));
        var type = fields(one(envelope, 1));
        if (!string(one(type, 1)).equals("v1") || !string(one(type, 2)).equals(kind)) {
            throw new IllegalArgumentException("快照对象类型或 API 版本不匹配");
        }
        if (envelope.containsKey(3) && one(envelope, 3).length > 0) throw new IllegalArgumentException("不支持压缩的快照对象");
        return one(envelope, 2);
    }
    static Map<Integer, List<byte[]>> fields(byte[] bytes) throws IOException {
        if (bytes.length > 4_194_304) throw new IllegalArgumentException("快照身份对象过大");
        Map<Integer, List<byte[]>> result = new HashMap<>();
        ByteArrayInputStream input = new ByteArrayInputStream(bytes);
        while (input.available() > 0) {
            long tag = varint(input);
            if (tag <= 0 || tag > Integer.MAX_VALUE) throw new IOException("protobuf 字段无效");
            int field = (int) tag >>> 3, wire = (int) tag & 7;
            if (wire == 0) varint(input);
            else if (wire == 1) input.skipNBytes(8);
            else if (wire == 5) input.skipNBytes(4);
            else if (wire == 2) {
                long size = varint(input);
                if (size < 0 || size > input.available()) throw new EOFException("protobuf 长度越界");
                result.computeIfAbsent(field, ignored -> new ArrayList<>()).add(input.readNBytes((int) size));
            } else throw new IOException("不支持的 protobuf 编码");
        }
        return result;
    }
    private static long varint(InputStream input) throws IOException {
        long value = 0;
        for (int shift = 0; shift < 63; shift += 7) {
            int next = input.read();
            if (next < 0) throw new EOFException();
            value |= (long) (next & 127) << shift;
            if ((next & 128) == 0) return value;
        }
        throw new IOException("varint 溢出");
    }
    private byte[] one(Map<Integer, List<byte[]>> fields, int number) {
        List<byte[]> values = fields.getOrDefault(number, List.of());
        if (values.size() != 1) throw new IllegalArgumentException("快照身份字段缺失或重复");
        return values.get(0);
    }
    private String string(byte[] value) { return new String(value, StandardCharsets.UTF_8); }
    private Map<?, ?> yaml(String value) {
        LoaderOptions options = new LoaderOptions();
        options.setMaxAliasesForCollections(0);
        options.setAllowDuplicateKeys(false);
        options.setNestingDepthLimit(30);
        options.setCodePointLimit(1_048_576);
        Object parsed = new Yaml(new SafeConstructor(options)).load(value);
        if (!(parsed instanceof Map<?, ?> map)) throw new IllegalArgumentException("快照集群配置格式无效");
        return map;
    }
    private byte[] certificateHash(byte[] pem) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(pem)).getEncoded());
    }
}
