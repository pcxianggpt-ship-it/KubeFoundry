package io.kubefactory.installer;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.kubefactory.cluster.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.*;
import javax.net.ssl.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.*;

class KubernetesSnapshotIdentityTest {
    ObjectMapper mapper = new ObjectMapper();
    KubernetesSnapshotIdentity identity = new KubernetesSnapshotIdentity(mapper);
    @Test void verifiesProtobufCaVersionAndOriginalNodesAndRejectsOtherClusterOrDamagedEncoding() throws Exception {
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init((KeyStore) null);
        var certificates = ((X509TrustManager) trust.getTrustManagers()[0]).getAcceptedIssuers();
        String ca = Base64.getEncoder().encodeToString(certificates[0].getEncoded());
        String otherCa = Base64.getEncoder().encodeToString(certificates[1].getEncoded());
        String kubeconfig = "clusters:\n- cluster:\n    certificate-authority-data: " + ca + "\n";
        String info = kv("/registry/configmaps/kube-public/cluster-info", wrap(field(2, mapEntry("kubeconfig", kubeconfig))));
        String config = kv("/registry/configmaps/kube-system/kubeadm-config", wrap(field(2, mapEntry("ClusterConfiguration", "kubernetesVersion: v1.30.14\n"))));
        byte[] node = wrapNode(field(3, field(5, concat(field(1, "InternalIP".getBytes()), field(2, "10.0.0.1".getBytes())))));
        String nodes = kv("/registry/minions/cp-a", node);
        Cluster cluster = new Cluster("original");
        ReflectionTestUtils.setField(cluster, "id", 1L);
        ReflectionTestUtils.setField(cluster, "kubernetesVersion", "1.30.14");
        Node control = new Node(cluster);
        ReflectionTestUtils.setField(control, "id", 1L);
        control.update("cp-a", "10.0.0.1", "", "control_plane", "root", 22);
        var snapshot = InstallationSnapshotPayload.capture(cluster, List.of(control));
        identity.verify(info, config, nodes, ca, snapshot);
        assertThatThrownBy(() -> identity.verify(info, config, nodes, otherCa, snapshot)).hasMessageContaining("CA 与原集群不一致");
        String wrongNodes = kv("/registry/minions/other-node", node);
        assertThatThrownBy(() -> identity.verify(info, config, wrongNodes, ca, snapshot)).hasMessageContaining("原拓扑不一致");
        String wrongVersion = kv("/registry/configmaps/kube-system/kubeadm-config", wrap(field(2, mapEntry("ClusterConfiguration", "kubernetesVersion: v1.31.0\n"))));
        assertThatThrownBy(() -> identity.verify(info, wrongVersion, nodes, ca, snapshot)).hasMessageContaining("版本");
        assertThatThrownBy(() -> KubernetesSnapshotIdentity.fields(new byte[]{18, 127})).isInstanceOf(IOException.class);
    }
    private String kv(String key, byte[] value) throws Exception {
        return mapper.writeValueAsString(Map.of("kvs", List.of(Map.of("key", Base64.getEncoder().encodeToString(key.getBytes(StandardCharsets.UTF_8)),
                "value", Base64.getEncoder().encodeToString(value)))));
    }
    private byte[] wrap(byte[] data) throws Exception { return envelope(data, "ConfigMap"); }
    private byte[] wrapNode(byte[] data) throws Exception { return envelope(data, "Node"); }
    private byte[] envelope(byte[] data, String kind) throws Exception { return concat(new byte[]{'k','8','s',0}, concat(field(1, concat(field(1, "v1".getBytes()), field(2, kind.getBytes()))), field(2, data))); }
    private byte[] mapEntry(String key, String value) throws Exception { return concat(field(1, key.getBytes(StandardCharsets.UTF_8)), field(2, value.getBytes(StandardCharsets.UTF_8))); }
    private byte[] field(int key, byte[] value) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        output.write((key << 3) | 2);
        int size = value.length;
        while (size >= 128) { output.write((size & 127) | 128); size >>>= 7; }
        output.write(size); output.write(value);
        return output.toByteArray();
    }
    private byte[] concat(byte[] a, byte[] b) throws Exception { ByteArrayOutputStream out = new ByteArrayOutputStream(); out.write(a); out.write(b); return out.toByteArray(); }
}
