package io.kubefactory.installer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 只读取随发行包提供的固定脚本，API 不接受脚本或服务器路径。 */
@Component
public class EtcdRestoreScripts {
    private final Path projectRoot;
    private final Path script;

    public EtcdRestoreScripts(@Value("${kubefactory.app-dir:${user.dir}}") String appDirectory) {
        projectRoot = InstallPlanFactory.discoverProjectRoot(Path.of(appDirectory));
        script = projectRoot.resolve("scripts/steps/restore/restore-etcd.sh");
    }

    public String command(Map<String, String> values) {
        try {
            if (!Files.isRegularFile(script, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("受管 etcd 恢复脚本不存在");
            }
            StringBuilder command = new StringBuilder("set -e\n");
            values.forEach((key, value) -> {
                if (!key.matches("KF_RESTORE_[A-Z0-9_]+")) throw new IllegalArgumentException("恢复环境变量不安全");
                command.append("export ").append(key).append('=')
                        .append(RuntimeEnvRenderer.shellQuote(value)).append('\n');
            });
            // 取消环境继承中的测试重定向；仅本地 Shell 测试可直接设置它。
            command.append("unset KF_SYSTEM_ROOT\n");
            // 截止与回切宽限均早于 SSH 的 60 分钟等待，防止 SSH 超时后远端继续切换数据。
            // 列表的 SSH 等待为 10 分钟，临时工具清理前也必须先终止远端扫描。
            String deadline = "list".equals(values.get("KF_RESTORE_ACTION"))
                    ? "--kill-after=30s 9m" : "--kill-after=10m 45m";
            return command.append("exec timeout --signal=TERM ").append(deadline).append(" /bin/bash -p -c ")
                    .append(RuntimeEnvRenderer.shellQuote(Files.readString(script))).toString();
        } catch (IOException exception) {
            throw new IllegalStateException("受管 etcd 恢复脚本读取失败", exception);
        }
    }

    public Path tool(String architecture) {
        if (!java.util.Set.of("amd64", "arm64").contains(architecture)) {
            throw new IllegalArgumentException("不支持的 etcdutl 架构");
        }
        Path versioned = projectRoot.resolve("tools/etcdutl-3.5.15-" + architecture);
        Path generic = projectRoot.resolve("tools/etcdutl-" + architecture);
        Path selected = Files.exists(versioned) ? versioned : generic;
        return Files.isRegularFile(selected, LinkOption.NOFOLLOW_LINKS) ? selected : null;
    }

    public Path yq(String architecture) {
        if (!java.util.Set.of("amd64", "arm64").contains(architecture)) {
            throw new IllegalArgumentException("不支持的 yq 架构");
        }
        Path path = projectRoot.resolve("tools/yq_linux_" + architecture);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("发行包缺少目标架构 yq");
        return path;
    }
}
