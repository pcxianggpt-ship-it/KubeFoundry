package io.kubefactory.cluster;

import static org.assertj.core.api.Assertions.assertThat;

import io.kubefactory.installer.ComponentMediaService;
import io.kubefactory.installer.PlannedComponentVersions;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ComponentCatalogVersionsTest {
    @TempDir Path root;

    @Test
    void readsProductVersionsFromMediaAndKeepsOtherImagesSeparate() throws Exception {
        write("kubemate/resources.yml", """
                apiVersion: apps/v1
                kind: Deployment
                spec:
                  template:
                    spec:
                      containers:
                        - image: registry:5000/amarsoft/kubemate:1.30.2.7
                        - image: registry:5000/amarsoft/kubemate-log-download:1.1.0
                """);
        write("helmapp/nfs/nfs-subdir-external-provisioner/Chart.yaml", """
                apiVersion: v2
                name: nfs-subdir-external-provisioner
                version: 4.0.18
                appVersion: 4.0.2
                """);
        write("prometheus/resources.yaml", """
                apiVersion: monitoring.coreos.com/v1
                kind: Prometheus
                spec:
                  version: v2.54.1
                ---
                spec:
                  containers:
                    - image: registry/metrics-server:v0.7.1
                """);
        var versions = service().resolve("1.30.14");
        assertThat(versions).containsEntry("kubemate_ui", "1.30.2.7")
                .containsEntry("nfs_provisioner", "4.0.2")
                .containsEntry("prometheus", "2.54.1")
                .containsEntry("metrics_server", "0.7.1");
        assertThat(versions).doesNotContainKeys("minio", "nfs_exports", "worker_mount");
        write("kubemate/resources.yml", "spec: {image: 'registry/amarsoft/kubemate:1.30.2.8'}\n");
        assertThat(service().resolve("1.30.14")).containsEntry("kubemate_ui", "1.30.2.8");
    }

    @Test
    void missingOrAmbiguousVersionsDoNotBlockConfigurationOrInventVersions() throws Exception {
        assertThat(service().resolve("1.30.14")).isEmpty();
        write("kubemate/resources.yml", """
                containers:
                  - image: registry/kubemate:1.30.2.7
                  - image: registry/kubemate:1.30.2.8
                """);
        assertThat(service().resolve("1.30.14")).doesNotContainKey("kubemate_ui");
        assertThat(service().resolve("../../elsewhere")).isEmpty();
    }

    private ComponentCatalogVersions service() {
        return new ComponentCatalogVersions(new ComponentMediaService(root), new PlannedComponentVersions());
    }

    private void write(String relative, String content) throws Exception {
        Path target = root.resolve("kube-media/03.setup_file/v1.30.14").resolve(relative);
        Files.createDirectories(target.getParent());
        Files.writeString(target, content);
    }
}
