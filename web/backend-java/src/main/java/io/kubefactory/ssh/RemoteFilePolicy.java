package io.kubefactory.ssh;

import java.io.IOException;
import java.time.Duration;

/** root 和 sudo 共用的远端文件操作；不限制父目录的属主、权限或符号链接。 */
public final class RemoteFilePolicy {
    private RemoteFilePolicy() { }

    static final String SCRIPT = """
            set -euo pipefail
            umask 077
            fail() { printf 'KF_FILE_ERROR: %s: %s\\n' "$1" "$2" >&2; exit 73; }
            checked_dir() {
                local path="$1" create="$2" segment current='' create_mode
                local -a segments
                [[ "$path" = /* ]] || fail "$path" '路径必须为绝对路径'
                IFS='/' read -r -a segments <<< "$path"
                for segment in / "${segments[@]}"; do
                    [ -n "$segment" ] || continue
                    case "$segment" in .|..) fail "$path" '路径包含越界片段' ;; esac
                    if [ "$segment" = / ]; then current=/; else current="${current%/}/${segment}"; fi
                    if [ ! -e "$current" ]; then
                        if [ "$create" = 2 ]; then continue; fi
                        [ "$create" = 1 ] || fail "$current" '目录不存在'
                        create_mode=0755
                        case "$current" in /tmp/kubefactory|/tmp/kubefactory/*) create_mode=0700 ;; esac
                        mkdir -m "$create_mode" -- "$current" || fail "$current" '创建目录失败'
                    fi
                    [ -d "$current" ] || fail "$current" '路径不是普通目录'
                done
            }
            checked_file() {
                local target="$1"
                checked_dir "$(dirname -- "$target")" 2
                [ ! -L "$target" ] || fail "$target" '文件为符号链接'
                if [ -e "$target" ]; then
                    [ -f "$target" ] || fail "$target" '目标不是普通文件'
                fi
            }
            atomic_install() {
                local source="$1" target="$2" parent temporary mode
                [ -f "$source" ] && [ ! -L "$source" ] || fail "$source" '暂存源不是普通文件'
                checked_file "$target"
                parent=$(dirname -- "$target")
                checked_dir "$parent" 1
                mode=$(stat -c '%a' -- "$source")
                if [ -e "$target" ]; then mode=$(stat -c '%a' -- "$target"); fi
                temporary=$(mktemp -- "${parent}/.kubefactory-upload.XXXXXXXXXX") \
                    || fail "$parent" '无法创建目标临时文件'
                mode=$(printf '%o' "$((8#${mode} & 0755))")
                if install -m "$mode" -- "$source" "$temporary" && mv -fT -- "$temporary" "$target"; then
                    :
                else
                    rm -f -- "$temporary"
                    fail "$target" '复制或原子替换失败，原文件未由本次替换'
                fi
            }
            """;

    static String script(SshSession session) {
        String uid = session.loginUid();
        if (uid == null || !uid.matches("[0-9]{1,10}")) {
            throw new IllegalArgumentException("文件操作需要已验证的登录 UID");
        }
        return SCRIPT;
    }

    static void run(SshService ssh, SshSession session, String operation, String body) throws IOException {
        SshCommandResult result = ssh.execute(session, script(session) + body, Duration.ofMinutes(2));
        if (result.exitCode() != 0) throw failure(operation, result);
    }

    static IOException failure(String operation, SshCommandResult result) {
        // 仅透传本策略生成的错误信息；不把任意远端输出或敏感内容并入异常。
        String detail = result.stderr().lines().filter(line -> line.startsWith("KF_FILE_ERROR: "))
                .map(line -> line.substring("KF_FILE_ERROR: ".length()))
                .collect(java.util.stream.Collectors.joining("; "));
        if (detail.isBlank()) detail = "退出码=" + result.exitCode() + "；请检查连接、免密 sudo 或文件系统状态";
        return new IOException(operation + "失败：" + detail);
    }

    static String quote(String value) { return AuthorizedKeysService.shellQuote(value); }
}
