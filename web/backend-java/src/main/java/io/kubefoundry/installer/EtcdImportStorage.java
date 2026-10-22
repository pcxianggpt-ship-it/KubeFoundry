package io.kubefoundry.installer;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

@Component
public class EtcdImportStorage {
    private final Path root;
    private final long limit;
    private final long quota;
    public EtcdImportStorage(@Value("${kubefoundry.data-dir:data}") String directory,
            @Value("${kubefoundry.etcd-import.max-bytes:2147483648}") long limit,
            @Value("${kubefoundry.etcd-import.max-staging-bytes:4294967296}") long quota) {
        root = Path.of(directory).toAbsolutePath().normalize().resolve("etcd-imports");
        if (limit < 1024 || limit > 16L * 1024 * 1024 * 1024) throw new IllegalArgumentException("快照上传限制无效");
        this.limit = limit;
        if (quota < limit) throw new IllegalArgumentException("快照暂存配额不能小于单文件限制");
        this.quota = quota;
    }
    public long limit() { return limit; }
    public Path spool() throws IOException { privateDirectory(root); return privateDirectory(root.resolve("spool")); }
    @jakarta.annotation.PostConstruct
    void recoverLocalStaging() throws IOException {
        privateDirectory(root);
        // Bean 初始化先于 HTTP 服务接收上传；这里只回收本功能的固定命名文件。
        try (var entries = Files.list(root)) {
            for (Path entry : entries.toList()) {
                if (entry.getFileName().toString().matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")) {
                    privateDirectory(entry);
                    cleanup(entry.getFileName().toString());
                }
            }
        }
        try (var files = Files.list(spool())) {
            for (Path path : files.toList()) {
                String name = path.getFileName().toString();
                if (name.startsWith("upload_") && name.endsWith(".tmp") && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    Files.delete(path);
                }
            }
        }
    }
    Path file(String id) {
        if (!id.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")) throw new IllegalArgumentException("导入 ID 无效");
        return root.resolve(id).resolve("snapshot.db");
    }
    record Upload(String id, Path path, String sha256, long bytes, String filename) { }
    synchronized Upload receive(MultipartFile file) throws IOException {
        String filename = file.getOriginalFilename();
        if (filename == null || filename.isBlank() || filename.length() > 160 || filename.contains("/")
                || filename.contains("\\") || filename.equals(".") || filename.equals("..")
                || filename.codePoints().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("快照文件名无效");
        if (file.isEmpty() || file.getSize() > limit) throw new IllegalArgumentException("快照为空或超过单文件大小限制");
        privateDirectory(root);
        long used = 0;
        try (var files = Files.walk(root)) {
            for (Path current : files.filter(value -> Files.isRegularFile(value, LinkOption.NOFOLLOW_LINKS)).toList()) {
                used = Math.addExact(used, Files.size(current));
            }
            if (file.getSize() > quota - used) throw new IllegalArgumentException("快照暂存总配额不足，请等待其他导入完成");
        }
        if (Files.getFileStore(root).getUsableSpace() < file.getSize() + 16_777_216) throw new IllegalArgumentException("管理端空间不足");
        String id = UUID.randomUUID().toString();
        privateDirectory(root.resolve(id));
        Path path = file(id);
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException exception) { throw new IllegalStateException(exception); }
        long bytes = 0;
        try (InputStream input = file.getInputStream(); OutputStream output = privateFile(path)) {
            byte[] buffer = new byte[65536];
            int count;
            while ((count = input.read(buffer)) >= 0) {
                bytes += count;
                if (bytes > limit) throw new IllegalArgumentException("快照超过单文件大小限制");
                if (bytes > quota - used) throw new IllegalArgumentException("快照暂存总配额不足");
                if (count > 0) { digest.update(buffer, 0, count); output.write(buffer, 0, count); }
            }
            if (bytes == 0) throw new IllegalArgumentException("快照为空");
        } catch (Exception exception) { cleanup(id); throw exception; }
        return new Upload(id, path, HexFormat.of().formatHex(digest.digest()), bytes, filename);
    }
    void cleanup(String id) throws IOException {
        Path path = file(id);
        if (Files.isSymbolicLink(path.getParent())) throw new IOException("暂存目录发生重定向");
        Files.deleteIfExists(path);
        Files.deleteIfExists(path.getParent());
    }
    private OutputStream privateFile(Path path) throws IOException {
        if (Files.getFileAttributeView(root, PosixFileAttributeView.class) != null) {
            Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } else Files.createFile(path); // Windows 继承仅授予所有者的目录 ACL。
        return Files.newOutputStream(path, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    }
    private Path privateDirectory(Path path) throws IOException {
        for (Path parent = path; parent != null; parent = parent.getParent()) {
            if (Files.isSymbolicLink(parent)) throw new IOException("导入目录不能包含符号链接");
            if (Files.exists(parent, LinkOption.NOFOLLOW_LINKS)
                    && Files.getFileAttributeView(parent, PosixFileAttributeView.class) != null) {
                var attributes = Files.readAttributes(parent, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                String owner = attributes.owner().getName();
                int mode = ((Number) Files.getAttribute(parent, "unix:mode", LinkOption.NOFOLLOW_LINKS)).intValue();
                if ((!owner.equals(System.getProperty("user.name")) && !owner.equals("root"))
                        || ((mode & 0022) != 0 && !(owner.equals("root") && (mode & 01000) != 0))) {
                    throw new IOException("导入暂存父目录属主或写权限不安全");
                }
            }
        }
        if (Files.getFileAttributeView(path.getRoot(), PosixFileAttributeView.class) != null) {
            Files.createDirectories(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } else Files.createDirectories(path);
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("导入暂存路径不是目录");
        var posix = Files.getFileAttributeView(path, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (posix != null) {
            UserPrincipal owner = path.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(System.getProperty("user.name"));
            if (!Files.getOwner(path).equals(owner)) throw new IOException("导入暂存目录不属于当前账号");
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
        } else {
            var acl = Files.getFileAttributeView(path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (acl == null) throw new IOException("文件系统无法保护敏感快照文件");
            UserPrincipal owner = Files.getOwner(path);
            acl.setAcl(List.of(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                    .setFlags(AclEntryFlag.DIRECTORY_INHERIT, AclEntryFlag.FILE_INHERIT).build()));
        }
        return path;
    }
}
