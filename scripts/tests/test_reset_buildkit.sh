#!/bin/bash

#===============================================================================
# 脚本名称：test_reset_buildkit.sh
# 功能：验证节点重置中的 BuildKit 停止、自启清理和失败中断
# 作者：KubeFactory Team
# 版本：1.0.0
#===============================================================================

set -o errexit -o nounset -o pipefail

PROJECT_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
RESET_SCRIPT="${PROJECT_ROOT}/scripts/steps/reset/reset-kubernetes-node.sh"
TEST_ROOT="$(mktemp -d)"
trap 'rm -rf -- "${TEST_ROOT}"' EXIT

bash -n "${RESET_SCRIPT}"
source <(awk '/^require_safe_work_dir "\$\{KF_K8S_HOME:-\}"/{exit} {print}' "${RESET_SCRIPT}")
managed_state_dir() { printf '%s\n' "${TEST_ROOT}/state"; }
log_info() { printf '[INFO] %s\n' "$*"; }
log_error() { printf '[ERROR] %s\n' "$*" >&2; }

systemctl() {
    printf '%s\n' "$*" >> "${TEST_ROOT}/systemctl.log"
    case "$*" in
        stop*) [ "${failure}" != stop ] || return 1 ;;
        'show buildkit.service --property=ActiveState'|'show buildkit.socket --property=ActiveState')
            [ "${failure}" != query ] || return 1
            if [ "${failure}" = active ]; then
                printf 'ActiveState=activating\n'
            else
                printf 'ActiveState=inactive\n'
            fi
            ;;
        disable*) [ "${failure}" != disable ] || return 1 ;;
        *) printf '未预期的 systemctl 调用: %s\n' "$*" >&2; return 99 ;;
    esac
    return 0
}

mkdir -p "${TEST_ROOT}/state"
failure=none
: > "${TEST_ROOT}/systemctl.log"
# 没有接管清单时不得操作主机上已有的 BuildKit。
cleanup_managed_buildkit
[ ! -s "${TEST_ROOT}/systemctl.log" ]

manifest="${TEST_ROOT}/state/manifest.tsv"
printf 'containerd.service\t/etc/systemd/system/containerd.service\tABSENT\t-\n' > "${manifest}"
cleanup_managed_buildkit
[ ! -s "${TEST_ROOT}/systemctl.log" ]

# 混合来源：两个单元都停止，只禁用安装前不存在的 socket。
printf 'buildkit.service\t/etc/systemd/system/buildkit.service\toriginal-checksum\tbackup\n' > "${manifest}"
printf 'buildkit.socket\t/etc/systemd/system/buildkit.socket\tABSENT\t-\n' >> "${manifest}"
cleanup_managed_buildkit
grep -Fxq 'stop buildkit.service buildkit.socket' "${TEST_ROOT}/systemctl.log"
grep -Fxq 'disable buildkit.socket' "${TEST_ROOT}/systemctl.log"
! grep -Eq '^disable .*buildkit\.service' "${TEST_ROOT}/systemctl.log"

# 两个单元都由安装创建，重复清理也应成功。
sed -i 's/original-checksum/ABSENT/' "${manifest}"
: > "${TEST_ROOT}/systemctl.log"
cleanup_managed_buildkit
cleanup_managed_buildkit
[ "$(grep -Fxc 'disable buildkit.service buildkit.socket' "${TEST_ROOT}/systemctl.log")" -eq 2 ]

# 原有的单个 service 仍停止，但不改变其原有自启设置。
printf 'buildkit.service\t/etc/systemd/system/buildkit.service\toriginal-checksum\tbackup\n' > "${manifest}"
: > "${TEST_ROOT}/systemctl.log"
cleanup_managed_buildkit
grep -Fxq 'stop buildkit.service' "${TEST_ROOT}/systemctl.log"
! grep -q '^disable ' "${TEST_ROOT}/systemctl.log"
! grep -Fq 'buildkit.socket' "${TEST_ROOT}/systemctl.log"

printf 'buildkit.service\t/etc/systemd/system/buildkit.service\tABSENT\t-\n' > "${manifest}"
for failure in stop query active disable; do
    : > "${TEST_ROOT}/systemctl.log"
    if (
        cleanup_managed_buildkit
        printf '不应继续删除数据或恢复配置\n'
    ) > "${TEST_ROOT}/${failure}.output" 2>&1; then
        printf '[FAIL] BuildKit %s 失败未中断重置\n' "${failure}" >&2
        exit 1
    fi
    grep -Fq '[ERROR]' "${TEST_ROOT}/${failure}.output"
    ! grep -Fq '不应继续删除数据或恢复配置' "${TEST_ROOT}/${failure}.output"
    [ "${failure}" = disable ] || ! grep -q '^disable ' "${TEST_ROOT}/systemctl.log"
done

# 执行入口必须先做所有权预检，且在删除数据、恢复配置前停妥 BuildKit。
preflight_line=$(grep -nFx 'preflight_managed_configuration' "${RESET_SCRIPT}" | cut -d: -f1)
buildkit_line=$(grep -nFx 'cleanup_managed_buildkit' "${RESET_SCRIPT}" | cut -d: -f1)
containerd_line=$(grep -nF 'systemctl stop containerd' "${RESET_SCRIPT}" | cut -d: -f1)
remove_line=$(grep -nF 'remove_managed_directory "${KF_CONTAINERD_ROOT:-}"' "${RESET_SCRIPT}" | cut -d: -f1)
restore_line=$(grep -nFx 'cleanup_managed_configuration' "${RESET_SCRIPT}" | cut -d: -f1)
[ "${preflight_line}" -lt "${buildkit_line}" ]
[ "${buildkit_line}" -lt "${containerd_line}" ]
[ "${buildkit_line}" -lt "${remove_line}" ]
[ "${buildkit_line}" -lt "${restore_line}" ]

printf '[PASS] 重置 BuildKit 停止、自启清理和失败中断检查通过\n'
