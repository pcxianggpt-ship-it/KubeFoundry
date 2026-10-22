package io.kubefoundry.installer;

import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import static org.assertj.core.api.Assertions.*;

class EtcdImportStorageTest {
    @TempDir Path root;
    @Test void storesSensitiveSnapshotsPrivatelyAndCleansOnlyTheGeneratedDirectory() throws Exception {
        var storage = new EtcdImportStorage(root.toString(), 4096, 8192);
        var upload = storage.receive(new MockMultipartFile("file", "snapshot.db", "application/octet-stream", "snapshot-bytes".getBytes()));
        assertThat(Files.readString(upload.path())).isEqualTo("snapshot-bytes");
        assertThat(upload.sha256()).hasSize(64);
        if (Files.getFileStore(root).supportsFileAttributeView("posix")) {
            assertThat(Files.getPosixFilePermissions(upload.path())).isEqualTo(PosixFilePermissions.fromString("rw-------"));
            assertThat(Files.getPosixFilePermissions(upload.path().getParent())).isEqualTo(PosixFilePermissions.fromString("rwx------"));
        }
        Files.writeString(root.resolve("unrelated"), "keep");
        storage.cleanup(upload.id());
        assertThat(Files.exists(upload.path().getParent())).isFalse();
        assertThat(Files.readString(root.resolve("unrelated"))).isEqualTo("keep");
    }
    @Test void rejectsTraversalQuotaAndMoreBytesThanTheDeclaredLength() throws Exception {
        var storage = new EtcdImportStorage(root.toString(), 1024, 1536);
        assertThatThrownBy(() -> storage.receive(new MockMultipartFile("file", "../../outside.db", "x", new byte[10])))
                .hasMessageContaining("文件名无效");
        var deceptive = new MockMultipartFile("file", "snapshot.db", "x", new byte[2048]) {
            @Override public long getSize() { return 1; }
        };
        assertThatThrownBy(() -> storage.receive(deceptive)).hasMessageContaining("大小限制");
        var upload = storage.receive(new MockMultipartFile("file", "first.db", "x", new byte[1024]));
        assertThatThrownBy(() -> storage.receive(new MockMultipartFile("file", "second.db", "x", new byte[1024])))
                .hasMessageContaining("总配额");
        storage.cleanup(upload.id());
    }

    @Test void startupCleansOnlyOwnedUploadFilesAndRejectsASymbolicLinkParent() throws Exception {
        var storage = new EtcdImportStorage(root.toString(), 4096, 8192);
        var upload = storage.receive(new MockMultipartFile("file", "snapshot.db", "x", new byte[20]));
        Path spool = storage.spool();
        Files.writeString(spool.resolve("upload_previous.tmp"), "private-stale-spool");
        Files.writeString(spool.resolve("unrelated.txt"), "keep");
        storage.recoverLocalStaging();
        assertThat(Files.exists(upload.path())).isFalse();
        assertThat(Files.exists(spool.resolve("upload_previous.tmp"))).isFalse();
        assertThat(Files.readString(spool.resolve("unrelated.txt"))).isEqualTo("keep");
        if (Files.getFileStore(root).supportsFileAttributeView("posix")) {
            Files.createSymbolicLink(root.resolve("redirect"), root.resolve("etcd-imports"));
            var redirected = new EtcdImportStorage(root.resolve("redirect").toString(), 4096, 8192);
            assertThatThrownBy(redirected::spool).hasMessageContaining("符号链接");
        }
    }
}
