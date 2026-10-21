package io.kubefoundry.ssh;

import java.io.IOException;
import java.time.Duration;

/** root 和 sudo 共用的远端路径规则；当前部署账号与 root 是受信主体。 */
public final class RemoteFilePolicy {
    private RemoteFilePolicy() { }

    static final String SCRIPT = """
            set -euo pipefail
            umask 077
            fail() { printf 'KF_FILE_ERROR: %s: %s\\n' "$1" "$2" >&2; exit 73; }
            checked_dir() {
                local path="$1" create="$2" segment current='' mode owner allow_login=0 create_mode
                local -a segments
                [[ "$path" = /* ]] || fail "$path" '路径必须为绝对路径'
                if [ -n "$work_root" ] && [[ "$path/" = "$work_root/"* ]]; then allow_login=1; fi
                IFS='/' read -r -a segments <<< "$path"
                for segment in / "${segments[@]}"; do
                    [ -n "$segment" ] || continue
                    case "$segment" in .|..) fail "$path" '路径包含越界片段' ;; esac
                    if [ "$segment" = / ]; then current=/; else current="${current%/}/${segment}"; fi
                    [ ! -L "$current" ] || fail "$current" '目录为符号链接'
                    if [ ! -e "$current" ]; then
                        if [ "$create" = 2 ]; then continue; fi
                        [ "$create" = 1 ] || fail "$current" '目录不存在'
                        create_mode=0755
                        case "$current" in /tmp/kubefoundry|/tmp/kubefoundry/*) create_mode=0700 ;; esac
                        mkdir -m "$create_mode" -- "$current" || fail "$current" '创建目录失败'
                    fi
                    [ -d "$current" ] || fail "$current" '路径不是普通目录'
                    owner=$(stat -c '%u' -- "$current") || fail "$current" '读取属主失败'
                    if [ "$owner" != 0 ]; then
                        [ "$allow_login" = 1 ] && [ "$owner" = "$login_uid" ] \
                            || fail "$current" "属主 UID=$owner，允许 root(0) 或工作目录内当前登录 UID=$login_uid"
                        case "$current" in
                            /etc|/etc/*|/usr|/usr/*|/var|/var/*|/root|/root/*|/bin|/bin/*|/sbin|/sbin/*|/lib|/lib/*|/lib64|/lib64/*|/boot|/boot/*)
                                fail "$current" '系统目录必须属于 root' ;;
                        esac
                    fi
                    mode=$(stat -c '%a' -- "$current") || fail "$current" '读取权限失败'
                    # POSIX ACL 的有效组类权限由 mode 的组位（ACL mask）表示。
                    if (( (8#${mode} & 0022) != 0 )); then
                        [ "$current" = /tmp ] && [ "$owner" = 0 ] && (( (8#${mode} & 01000) != 0 )) \
                            || fail "$current" "权限 $mode 允许组或其他账号写入（含有效 ACL 写权限）"
                    fi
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
                temporary=$(mktemp -- "${parent}/.kubefoundry-upload.XXXXXXXXXX") \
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
        return script(session.loginUid(), session.workDirectory());
    }

    private static String script(String uid, String workDirectory) {
        if (uid == null || !uid.matches("[0-9]{1,10}")) {
            throw new IllegalArgumentException("文件操作需要已验证的登录 UID");
        }
        return "login_uid=" + quote(uid) + "\nwork_root=" + quote(workDirectory) + "\n" + SCRIPT;
    }

    /** 预检查只检查已有父链，不创建目录，并将结果与 SSH/提权结果分开报告。 */
    public static String precheckCommand(String workDirectory) {
        String normalized = SshService.normalizeRemoteDirectory(workDirectory);
        String check = "(\n" + "login_uid=${KF_SSH_LOGIN_UID:?未验证登录UID}\nwork_root=" + quote(normalized)
                + "\n" + SCRIPT + "checked_dir \"$work_root\" 2\nchecked_dir /tmp 0\n)";
        // $( 后保留换行，避免子 shell 的左括号被 Bash 解析为 $(( 算术展开。
        return "\nif path_detail=$(\n" + check + " 2>&1\n); then\n"
                + "  echo '__KF__WORK_PATH=pass'\nelse\n  echo '__KF__WORK_PATH=fail'\n"
                + "  printf '__KF__WORK_PATH_DETAIL=%s\\n' \"$path_detail\"\nfi\n";
    }

    static void run(SshService ssh, SshSession session, String operation, String body) throws IOException {
        SshCommandResult result = ssh.execute(session, script(session) + body, Duration.ofMinutes(2));
        if (result.exitCode() != 0) throw failure(operation, result);
    }

    static IOException failure(String operation, SshCommandResult result) {
        // 仅透传本策略生成的权限元数据；不把任意远端输出或敏感内容并入异常。
        String detail = result.stderr().lines().filter(line -> line.startsWith("KF_FILE_ERROR: "))
                .map(line -> line.substring("KF_FILE_ERROR: ".length()))
                .collect(java.util.stream.Collectors.joining("; "));
        if (detail.isBlank()) detail = "退出码=" + result.exitCode() + "；请检查连接、免密 sudo 或文件系统状态";
        return new IOException(operation + "失败：" + detail);
    }

    static String quote(String value) { return AuthorizedKeysService.shellQuote(value); }
}
