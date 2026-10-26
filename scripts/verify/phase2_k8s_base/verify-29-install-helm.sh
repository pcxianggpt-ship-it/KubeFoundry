#!/bin/bash

set -o nounset -o pipefail

[ -x /usr/local/bin/helm ] || { printf '[INFO] 受管 Helm 未安装\n'; exit 10; }
checksum=
# 兼容旧品牌标记；任一证据无效或两份证据冲突都不能跳过。
for marker in /usr/local/lib/kubefactory/helm.sha256 /usr/local/lib/kubefoundry/helm.sha256; do
    if [ -e "${marker}" ] || [ -L "${marker}" ]; then
        [ -f "${marker}" ] && [ -r "${marker}" ] && [ ! -L "${marker}" ] && [ ! -L "$(dirname "${marker}")" ] \
            && [ "$(wc -l < "${marker}")" -eq 1 ] && grep -Eq '^[0-9a-f]{64}$' "${marker}" || {
            printf '[ERROR] Helm 受管标记无效\n' >&2; exit 20;
        }
        candidate=$(cat "${marker}")
        [ -z "${checksum}" ] || [ "${checksum}" = "${candidate}" ] || { printf '[ERROR] 新旧 Helm 标记不一致\n' >&2; exit 20; }
        checksum=${candidate}
    fi
done
[ -n "${checksum}" ] || { printf '[INFO] Helm 受管标记不存在\n'; exit 10; }
[ ! -L /usr/local/bin/helm ] && [ "$(sha256sum /usr/local/bin/helm | awk '{print $1}')" = "${checksum}" ] \
    || { printf '[ERROR] Helm 文件与受管标记不匹配\n' >&2; exit 20; }
version=$(timeout --foreground "${KF_VERIFY_COMMAND_TIMEOUT:-30s}" /usr/local/bin/helm version --short 2>/dev/null)
status=$?
case "${status}" in
    0)
        case "${version}" in
            v4.0.0|v4.0.0+*) printf '[SUCCESS] 受管 Helm v4.0.0 已就绪\n' ;;
            *) printf '[INFO] 受管 Helm 版本需要更新为 v4.0.0\n'; exit 10 ;;
        esac
        ;;
    124|137) printf '[ERROR] 验证命令超时\n' >&2; exit 21 ;;
    *) printf '[ERROR] Helm 版本查询失败\n' >&2; exit 20 ;;
esac
