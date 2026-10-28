package io.kubefactory.ssh;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** 上传前检查目录类型、已有目标文件及分区容量；不创建目录或改写文件。 */
final class FileTransferPreflight {
    private FileTransferPreflight() { }

    static final String CAPACITY_SCRIPT = """
            declare -A required_bytes=() required_inodes=() capacity_paths=()
            reserve_space() {
                local path="$1" bytes="$2" inodes="$3" existing="$1" device
                while [ ! -d "$existing" ]; do existing=$(dirname -- "$existing"); done
                device=$(stat -c '%d' -- "$existing") || fail "$existing" '读取分区失败'
                required_bytes[$device]=$(( ${required_bytes[$device]:-0} + bytes + inodes * 4096 ))
                required_inodes[$device]=$(( ${required_inodes[$device]:-0} + inodes ))
                capacity_paths[$device]="$existing"
            }
            verify_space() {
                local device path available free_inodes needed
                for device in "${!capacity_paths[@]}"; do
                    path=${capacity_paths[$device]}
                    available=$(df -PB1 -- "$path" | awk 'NR==2 {print $4}')
                    free_inodes=$(df -Pi -- "$path" | awk 'NR==2 {print $4}')
                    [[ "$available" =~ ^[0-9]+$ ]] || fail "$path" '无法确定分区可用空间'
                    needed=$(( ${required_bytes[$device]} + 16777216 ))
                    (( available >= needed )) || fail "$path" "空间不足：可用 $available 字节，需要至少 $needed 字节（含暂存和目标文件）"
                    [[ "$free_inodes" =~ ^[0-9]+$ ]] || fail "$path" '无法确定分区可用 inode'
                    (( free_inodes >= ${required_inodes[$device]} + 16 )) || fail "$path" '可用 inode 不足'
                done
            }
            """;

    static void check(SshService ssh, SshSession session, List<SshService.Upload> uploads) throws IOException {
        if (!session.hasRootContext()) return;
        List<String> checks = new ArrayList<>();
        StringBuilder capacity = new StringBuilder(CAPACITY_SCRIPT);
        long stageBytes = 0;
        long stageInodes = 0;
        for (SshService.Upload upload : uploads) {
            Path source = upload.local().toAbsolutePath().normalize();
            String target = SshService.normalizeRemoteDirectory(upload.remote());
            long bytes = 0;
            long inodes = 1;
            if (upload.directory()) {
                SshService.rejectUnsafeLocalPath(source, source, true);
                if (!Files.isDirectory(source)) throw new IOException("本地上传目录不存在: " + source);
                checks.add("checked_dir " + q(target) + " 2\n");
                try (var paths = Files.walk(source)) {
                    for (Path path : paths.toList()) {
                        boolean directory = Files.isDirectory(path, java.nio.file.LinkOption.NOFOLLOW_LINKS);
                        SshService.rejectUnsafeLocalPath(source, path, directory);
                        String remote = SshService.remotePathFor(source, path, target);
                        checks.add((directory ? "checked_dir " : "checked_file ") + q(remote)
                                + (directory ? " 2\n" : "\n"));
                        if (!directory) bytes = Math.addExact(bytes, Files.size(path));
                        inodes++;
                    }
                }
            } else {
                SshService.rejectUnsafeLocalPath(source, source, false);
                bytes = Files.size(source);
                checks.add("checked_file " + q(target) + "\n");
            }
            String directory = upload.directory() ? target : target.substring(0, target.lastIndexOf('/'));
            if (directory.isEmpty()) directory = "/";
            capacity.append("reserve_space ").append(q(directory)).append(' ').append(bytes)
                    .append(' ').append(inodes).append('\n');
            stageBytes = Math.max(stageBytes, bytes);
            stageInodes = Math.max(stageInodes, inodes);
        }
        // 同节点逐项传输，只需保留最大一项私有暂存；目标和暂存同分区时自动相加。
        if (session.usesSudo()) {
            checks.add("checked_dir /tmp 0\n");
            capacity.append("reserve_space /tmp ").append(stageBytes).append(' ').append(stageInodes).append('\n');
        }
        StringBuilder batch = new StringBuilder();
        for (String check : checks) {
            if (batch.length() + check.length() > 12000) {
                RemoteFilePolicy.run(ssh, session, "上传前路径检查", batch.toString());
                batch.setLength(0);
            }
            batch.append(check);
        }
        if (!batch.isEmpty()) RemoteFilePolicy.run(ssh, session, "上传前路径检查", batch.toString());
        if (!uploads.isEmpty()) RemoteFilePolicy.run(ssh, session, "上传前空间检查", capacity + "verify_space\n");
    }

    private static String q(String value) { return RemoteFilePolicy.quote(value); }
}
