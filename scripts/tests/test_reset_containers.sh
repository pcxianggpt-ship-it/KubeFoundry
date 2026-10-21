#!/bin/bash
set -o errexit -o nounset -o pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
TMP=$(mktemp -d)
trap 'rm -rf -- "${TMP}"' EXIT

BIN="${TMP}/bin"
SYSTEM_BIN="${TMP}/system-bin"
mkdir -p "${BIN}" "${SYSTEM_BIN}"

cat > "${BIN}/systemctl" <<'EOF'
#!/bin/bash
if [ "$*" = 'is-active --quiet containerd' ]; then
    [ "${KF_TEST_CONTAINERD_ACTIVE:-0}" = 1 ] && exit 0
    exit 3
fi
exit 0
EOF
cat > "${BIN}/nerdctl" <<'EOF'
#!/bin/bash
printf '%s\n' "$*" >> "${KF_TEST_NERDCTL_LOG}"
case "$*" in
    'ps -aq')
        [ "${KF_TEST_QUERY_FAILURE:-0}" = 1 ] && exit 17
        printf '%s\n' "${KF_TEST_CONTAINER_IDS:-}"
        ;;
    'rm -f '*)
        container_id="${3:-}"
        if [ "${container_id}" = "${KF_TEST_DELETE_FAILURE:-}" ]; then
            exit 19
        fi
        exit 0
        ;;
    *)
        exit 99
        ;;
esac
EOF
cp "${BIN}/systemctl" "${SYSTEM_BIN}/systemctl"
chmod +x "${BIN}/systemctl" "${BIN}/nerdctl" "${SYSTEM_BIN}/systemctl"

export PATH="${BIN}:${PATH}"
export KF_TEST_NERDCTL_LOG="${TMP}/nerdctl.log"
export KF_K8S_HOME="${TMP}/k8s"
export KF_CONTAINERD_ROOT="${TMP}/containerd-root"
mkdir -p "${KF_K8S_HOME}" "${KF_CONTAINERD_ROOT}"
log_info() { printf '%s\n' "$*" >> "${TMP}/reset.log"; }
log_success() { :; }
log_warn() { :; }
log_error() { printf '%s\n' "$*" >&2; }
export -f log_info log_success log_warn log_error

source <(awk '/^require_safe_work_dir "\$\{KF_K8S_HOME:-\}"/{exit} {print}' \
    "${ROOT}/scripts/steps/reset/reset-kubernetes-node.sh")

export KF_TEST_CONTAINERD_ACTIVE=1
export KF_TEST_CONTAINER_IDS=''
: > "${KF_TEST_NERDCTL_LOG}"
cleanup_runtime_containers
grep -Fxq 'ps -aq' "${KF_TEST_NERDCTL_LOG}"
! grep -q '^rm -f ' "${KF_TEST_NERDCTL_LOG}"

: > "${KF_TEST_NERDCTL_LOG}"
export KF_TEST_CONTAINER_IDS=$'running-id\nstopped-id'
cleanup_runtime_containers
grep -Fxq 'ps -aq' "${KF_TEST_NERDCTL_LOG}"
grep -Fxq 'rm -f running-id' "${KF_TEST_NERDCTL_LOG}"
grep -Fxq 'rm -f stopped-id' "${KF_TEST_NERDCTL_LOG}"

: > "${KF_TEST_NERDCTL_LOG}"
export KF_NODE_ROLE=worker
export KF_TEST_CONTAINER_IDS='worker-container'
cleanup_registry
cleanup_runtime_containers
grep -Fxq 'rm -f worker-container' "${KF_TEST_NERDCTL_LOG}"

export KF_TEST_QUERY_FAILURE=1
if (cleanup_runtime_containers) > "${TMP}/query-failure.log" 2>&1; then
    printf '%s\n' 'nerdctl 查询失败未被传播' >&2
    exit 1
fi
grep -Fq '查询默认 namespace 容器失败' "${TMP}/query-failure.log"
unset KF_TEST_QUERY_FAILURE

export KF_TEST_CONTAINER_IDS=$'first-id\nfailed-id\nlast-id'
export KF_TEST_DELETE_FAILURE=failed-id
if (cleanup_runtime_containers) > "${TMP}/delete-failure.log" 2>&1; then
    printf '%s\n' 'nerdctl 删除失败未被传播' >&2
    exit 1
fi
grep -Fq '删除默认 namespace 容器失败: failed-id' "${TMP}/delete-failure.log"
! grep -Fxq 'rm -f last-id' "${KF_TEST_NERDCTL_LOG}"
unset KF_TEST_DELETE_FAILURE

: > "${KF_TEST_NERDCTL_LOG}"
export KF_TEST_CONTAINER_IDS='repeat-id'
cleanup_runtime_containers
export KF_TEST_CONTAINER_IDS=''
cleanup_runtime_containers
test "$(grep -cFx 'ps -aq' "${KF_TEST_NERDCTL_LOG}")" -eq 2
test "$(grep -cFx 'rm -f repeat-id' "${KF_TEST_NERDCTL_LOG}")" -eq 1

OLD_PATH="${PATH}"
export PATH="${SYSTEM_BIN}"
export KF_TEST_CONTAINERD_ACTIVE=1
if (cleanup_runtime_containers) > "${TMP}/missing-nerdctl-active.log" 2>&1; then
    printf '%s\n' 'containerd 运行时缺少 nerdctl 未被拒绝' >&2
    exit 1
fi
export PATH="${OLD_PATH}"
grep -Fq '缺少 nerdctl' "${TMP}/missing-nerdctl-active.log"

export PATH="${SYSTEM_BIN}"
export KF_TEST_CONTAINERD_ACTIVE=0
if (cleanup_runtime_containers) > "${TMP}/missing-nerdctl-data.log" 2>&1; then
    printf '%s\n' '仍有 containerd 数据时缺少 nerdctl 未被拒绝' >&2
    exit 1
fi
export PATH="${OLD_PATH}"
grep -Fq '缺少 nerdctl' "${TMP}/missing-nerdctl-data.log"

rm -rf -- "${KF_CONTAINERD_ROOT}"
export PATH="${SYSTEM_BIN}"
if ! cleanup_runtime_containers > "${TMP}/missing-nerdctl-inactive.log" 2>&1; then
    printf '%s\n' 'containerd 未安装时缺少 nerdctl 被错误拒绝' >&2
    exit 1
fi
export PATH="${OLD_PATH}"
grep -Fq '跳过默认 namespace 容器清理' "${TMP}/reset.log"

mkdir -p "${KF_CONTAINERD_ROOT}"
: > "${KF_TEST_NERDCTL_LOG}"
export KF_TEST_CONTAINER_IDS=''
cleanup_runtime_containers
grep -Fxq 'ps -aq' "${KF_TEST_NERDCTL_LOG}"

reset_script="${ROOT}/scripts/steps/reset/reset-kubernetes-node.sh"
reset_kubeadm_line=$(grep -nF 'kubeadm reset -f' "${reset_script}" | cut -d: -f1)
reset_kubelet_line=$(grep -nF 'systemctl stop kubelet' "${reset_script}" | cut -d: -f1)
reset_container_line=$(grep -nF 'cleanup_runtime_containers' "${reset_script}" | tail -n 1 | cut -d: -f1)
reset_stop_containerd_line=$(grep -nF 'systemctl stop containerd' "${reset_script}" | cut -d: -f1)
reset_remove_root_line=$(grep -nF 'remove_managed_directory "${KF_CONTAINERD_ROOT:-}"' "${reset_script}" | cut -d: -f1)
test "${reset_kubeadm_line}" -lt "${reset_kubelet_line}"
test "${reset_kubelet_line}" -lt "${reset_container_line}"
test "${reset_container_line}" -lt "${reset_stop_containerd_line}"
test "${reset_stop_containerd_line}" -lt "${reset_remove_root_line}"
grep -Fq 'nerdctl ps -aq' "${reset_script}"
! grep -Fq 'nerdctl -n ' "${reset_script}"

VERIFY_BIN="${TMP}/verify-bin"
mkdir -p "${VERIFY_BIN}"
cp "${BIN}/systemctl" "${VERIFY_BIN}/systemctl"
cp "${BIN}/nerdctl" "${VERIFY_BIN}/nerdctl"
chmod +x "${VERIFY_BIN}/systemctl" "${VERIFY_BIN}/nerdctl"
export PATH="${VERIFY_BIN}:${OLD_PATH}"
export KF_TEST_CONTAINERD_ACTIVE=1
export KF_TEST_CONTAINER_IDS=''
: > "${KF_TEST_NERDCTL_LOG}"
source <(awk '/^require_safe_work_dir "\$\{KF_K8S_HOME:-\}"/{exit} {print}' \
    "${ROOT}/scripts/verify/reset/verify-reset-kubernetes-node.sh")
verify_runtime_containers
grep -Fxq 'ps -aq' "${KF_TEST_NERDCTL_LOG}"

export KF_TEST_CONTAINER_IDS='leftover-id'
if (verify_runtime_containers) > "${TMP}/verify-leftover.log" 2>&1; then
    printf '%s\n' '验证未拒绝残留容器' >&2
    exit 1
fi
grep -Fq '默认 namespace 仍有容器' "${TMP}/verify-leftover.log"

export KF_TEST_QUERY_FAILURE=1
if (verify_runtime_containers) > "${TMP}/verify-query-failure.log" 2>&1; then
    printf '%s\n' '验证未传播 nerdctl 查询失败' >&2
    exit 1
fi
grep -Fq '查询默认 namespace 容器失败' "${TMP}/verify-query-failure.log"
unset KF_TEST_QUERY_FAILURE

export PATH="${SYSTEM_BIN}"
if (verify_runtime_containers) > "${TMP}/verify-missing-nerdctl.log" 2>&1; then
    printf '%s\n' '验证未拒绝运行中的 containerd 缺少 nerdctl' >&2
    exit 1
fi
export PATH="${OLD_PATH}"
grep -Fq '缺少 nerdctl' "${TMP}/verify-missing-nerdctl.log"

export PATH="${SYSTEM_BIN}"
export KF_TEST_CONTAINERD_ACTIVE=0
if (verify_runtime_containers) > "${TMP}/verify-missing-nerdctl-data.log" 2>&1; then
    printf '%s\n' '验证未拒绝仍有 containerd 数据时缺少 nerdctl' >&2
    exit 1
fi
export PATH="${OLD_PATH}"
grep -Fq '缺少 nerdctl' "${TMP}/verify-missing-nerdctl-data.log"

rm -rf -- "${KF_CONTAINERD_ROOT}"
export PATH="${OLD_PATH}"
verify_runtime_containers

printf 'reset container cleanup tests passed\n'
