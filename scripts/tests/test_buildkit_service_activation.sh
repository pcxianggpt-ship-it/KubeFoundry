#!/bin/bash

#===============================================================================
# 脚本名称：test_buildkit_service_activation.sh
# 功能：验证 BuildKit 重装切换监听方式、首次启动及失败诊断
# 作者：KubeFactory Team
# 版本：1.0.0
#===============================================================================

set -o errexit -o nounset -o pipefail

PROJECT_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
INSTALL_SCRIPT="${KF_TEST_INSTALL_SCRIPT:-${PROJECT_ROOT}/scripts/steps/phase2_k8s_base/16-install-containerd.sh}"
TEST_ROOT="$(mktemp -d)"
trap 'rm -rf -- "${TEST_ROOT}"' EXIT

bash -n "${INSTALL_SCRIPT}"

awk '
    /^systemctl daemon-reload$/ && !capture { capture = 1 }
    capture && /^# 安装nerdctl/ { exit }
    capture { print }
' "${INSTALL_SCRIPT}" > "${TEST_ROOT}/activation.sh"
[ -s "${TEST_ROOT}/activation.sh" ]

log_error() { printf '[ERROR] %s\n' "$*" >&2; }

# 模拟已运行的旧进程直接占用监听地址，只有停掉进程后 socket 才能绑定；
# fd:// 模式的新进程必须收到 socket 激活传入的监听句柄。
systemctl() {
    printf '%s\n' "$*" >> "${call_log}"
    case "$*" in
        daemon-reload) return 0 ;;
        'cat buildkit.socket') [ "${has_socket}" -eq 1 ] ;;
        'is-active --quiet buildkit.service') [ "${service_active}" -eq 1 ] ;;
        'stop buildkit.service'|'stop buildkit.service buildkit.socket')
            [ "${failure}" != stop ] || return 1
            service_active=0
            socket_active=0
            ;;
        'enable --now buildkit.socket')
            [ "${failure}" != socket ] && [ "${service_active}" -eq 0 ] || return 1
            socket_active=1
            ;;
        'enable buildkit.service --now'|'restart buildkit.service')
            if [ "$*" = 'enable buildkit.service --now' ] && [ "${service_active}" -eq 1 ]; then
                return 0
            fi
            [ "${failure}" != service ] || return 1
            if [ "${has_socket}" -eq 1 ] && [ "${socket_active}" -eq 0 ]; then
                printf 'no sockets found via socket activation\n' >&2
                return 1
            fi
            service_active=1
            ;;
        status*) printf 'mock systemd status\n' >&2; return 3 ;;
        *) printf '未预期的 systemctl 调用: %s\n' "$*" >&2; return 99 ;;
    esac
}

journalctl() {
    printf 'journalctl %s\n' "$*" >> "${call_log}"
    printf 'mock service diagnostic\n' >&2
    return 4
}

for scenario in existing_direct fresh_socket direct_only; do
    (
        call_log="${TEST_ROOT}/${scenario}.calls"
        failure=none
        has_socket=1
        service_active=0
        socket_active=0
        case "${scenario}" in
            existing_direct) service_active=1 ;;
            direct_only) has_socket=0 ;;
        esac
        source "${TEST_ROOT}/activation.sh"
        [ "${service_active}" -eq 1 ]
        [ "${socket_active}" -eq "${has_socket}" ]
        # 相同状态下再次运行仍必须成功。
        source "${TEST_ROOT}/activation.sh"
        [ "${service_active}" -eq 1 ]
        [ "${socket_active}" -eq "${has_socket}" ]
    )
done

for failure in stop socket service; do
    call_log="${TEST_ROOT}/${failure}.calls"
    if (
        set -o errexit
        has_socket=1
        service_active=1
        socket_active=0
        source "${TEST_ROOT}/activation.sh"
        printf '不应执行后续安装\n'
    ) > "${TEST_ROOT}/${failure}.output" 2>&1; then
        printf '[FAIL] BuildKit %s 失败没有中断安装\n' "${failure}" >&2
        exit 1
    fi
    ! grep -Fq '不应执行后续安装' "${TEST_ROOT}/${failure}.output"
    grep -Fq '[ERROR]' "${TEST_ROOT}/${failure}.output"
    if [ "${failure}" = stop ] || [ "${failure}" = socket ]; then
        ! grep -Fqx 'enable buildkit.service --now' "${call_log}"
    fi
    if [ "${failure}" != stop ]; then
        grep -Fq 'mock systemd status' "${TEST_ROOT}/${failure}.output"
        grep -Fq 'mock service diagnostic' "${TEST_ROOT}/${failure}.output"
    fi
done

printf '[PASS] BuildKit 监听模式切换、重复执行及服务失败诊断通过\n'
