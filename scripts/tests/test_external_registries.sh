#!/bin/bash

#===============================================================================
# 脚本名称：test_external_registries.sh
# 功能：验证外部仓库协议、TLS、幂等、冲突保护与受管清理
# 作者：KubeFoundry Team
# 版本：0.3.3
#===============================================================================

set -euo pipefail
PROJECT_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TEST_ROOT="$(mktemp -d)"
trap 'rm -rf -- "${TEST_ROOT}"' EXIT
export KF_MANAGED_STATE_DIR="${TEST_ROOT}/state"
source "${PROJECT_ROOT}/scripts/lib/managed_config.sh"
certs_dir="${TEST_ROOT}/certs.d"

# 执行生产配置渲染段，覆盖默认空路径、缺少字段与缺少 registry 段。
INSTALL_SCRIPT="${PROJECT_ROOT}/scripts/steps/phase2_k8s_base/16-install-containerd.sh"
awk '
    /^# 启用 CRI/ { capture = 1; next }
    capture && (/^kf_install_replacement/ || /^if ! containerd --config/) { exit }
    capture { print }
' "${INSTALL_SCRIPT}" > "${TEST_ROOT}/enable-cri-hosts.sh"
for fixture in empty missing_field missing_section; do
    containerd_config="${TEST_ROOT}/${fixture}.toml"
    containerd_registry_config="${TEST_ROOT}/${fixture}.tmp"
    case "${fixture}" in
        empty) printf '%s\n' '[plugins."io.containerd.grpc.v1.cri".registry]' '  config_path = ""' '[plugins.other]' > "${containerd_config}" ;;
        missing_field) printf '%s\n' '[plugins."io.containerd.grpc.v1.cri".registry]' '[plugins.other]' > "${containerd_config}" ;;
        missing_section) printf '%s\n' 'version = 2' '[plugins.other]' > "${containerd_config}" ;;
    esac
    source "${TEST_ROOT}/enable-cri-hosts.sh"
    grep -Fqx '    config_path = "/etc/containerd/certs.d"' "${containerd_config}"
    original_config="$(cat "${containerd_config}")"
    source "${TEST_ROOT}/enable-cri-hosts.sh"
    [ "$(cat "${containerd_config}")" = "${original_config}" ]
done

mkdir -p "${certs_dir}/user.example"
printf '%s\n' '# user-owned configuration' > "${certs_dir}/user.example/hosts.toml"
export KF_EXTERNAL_REGISTRIES=$'http://mirror.example:5001\tfalse\nhttps://selfsigned.example:5443\ttrue\nhttps://verified.example\tfalse'

kf_install_external_registries "${certs_dir}" 10.0.0.9 5000
kf_verify_external_registries "${certs_dir}" 10.0.0.9 5000
grep -Fqx 'server = "http://mirror.example:5001"' "${certs_dir}/mirror.example:5001/hosts.toml"
! grep -Fq skip_verify "${certs_dir}/mirror.example:5001/hosts.toml"
grep -Fqx '  skip_verify = true' "${certs_dir}/selfsigned.example:5443/hosts.toml"
grep -Fqx '  skip_verify = false' "${certs_dir}/verified.example/hosts.toml"
first_manifest="$(cat "${KF_MANAGED_MANIFEST}")"
kf_install_external_registries "${certs_dir}" 10.0.0.9 5000
[ "$(cat "${KF_MANAGED_MANIFEST}")" = "${first_manifest}" ]

# 未受管文件与用户改动必须拒绝，不能因标记存在就覆盖。
saved_registries="${KF_EXTERNAL_REGISTRIES}"
export KF_EXTERNAL_REGISTRIES=$'https://user.example\tfalse'
if kf_install_external_registries "${certs_dir}" 10.0.0.9 5000; then exit 1; fi
grep -Fqx '# user-owned configuration' "${certs_dir}/user.example/hosts.toml"
export KF_EXTERNAL_REGISTRIES="${saved_registries}"
cp "${certs_dir}/verified.example/hosts.toml" "${TEST_ROOT}/verified.original"
printf '%s\n' '# user changed this file' >> "${certs_dir}/verified.example/hosts.toml"
if kf_install_external_registries "${certs_dir}" 10.0.0.9 5000; then exit 1; fi
if kf_verify_external_registries "${certs_dir}" 10.0.0.9 5000; then exit 1; fi
cp "${TEST_ROOT}/verified.original" "${certs_dir}/verified.example/hosts.toml"

for bad in \
    $'https://user:pass@example\tfalse' \
    $'https://example/../escape\tfalse' \
    $'https://example/%2e%2e\tfalse' \
    $'https://example?token=secret\tfalse' \
    $'https://example#fragment\tfalse' \
    $'https://example"\tfalse' \
    $'https://$(touch-injected)\tfalse' \
    $'http://example\ttrue' \
    $'https://example\tfalse\tother' \
    $'https://example:0\tfalse' \
    $'https://example:65536\tfalse' \
    $'https://[:1::2]\tfalse' \
    $'https://example\tfalse\nhttp://example\tfalse' \
    $'http://10.0.0.9:5000\tfalse' \
    $'https://registry:5000\tfalse'; do
    export KF_EXTERNAL_REGISTRIES="${bad}"
    if kf_validate_external_registries 10.0.0.9 5000; then
        printf '[FAIL] 接受非法外部仓库参数\n' >&2
        exit 1
    fi
done

export KF_EXTERNAL_REGISTRIES=$'http://defaults.example:80\tfalse\nhttps://defaults.example:443\tfalse\nhttps://defaults.example\tfalse'
kf_validate_external_registries 10.0.0.9 5000
[ "${KF_EXTERNAL_REGISTRY_AUTHORITIES[0]}" = defaults.example:80 ]
[ "${KF_EXTERNAL_REGISTRY_AUTHORITIES[1]}" = defaults.example:443 ]
[ "${KF_EXTERNAL_REGISTRY_AUTHORITIES[2]}" = defaults.example ]

# 删除列表项只清理本工具拥有的 hosts.toml；同目录的自定义 CA 必须保留。
printf '%s\n' 'user certificate' > "${certs_dir}/selfsigned.example:5443/custom-ca.crt"
export KF_EXTERNAL_REGISTRIES=$'https://verified.example\tfalse'
if kf_verify_external_registries "${certs_dir}" 10.0.0.9 5000; then exit 1; fi
kf_install_external_registries "${certs_dir}" 10.0.0.9 5000
[ ! -e "${certs_dir}/mirror.example:5001" ]
[ ! -e "${certs_dir}/selfsigned.example:5443/hosts.toml" ]
grep -Fqx 'user certificate' "${certs_dir}/selfsigned.example:5443/custom-ca.crt"
kf_verify_external_registries "${certs_dir}" 10.0.0.9 5000

# 拒绝指向用户目录的符号链接。
ln -s "${TEST_ROOT}" "${certs_dir}/linked.example"
export KF_EXTERNAL_REGISTRIES=$'https://linked.example\tfalse'
if kf_install_external_registries "${certs_dir}" 10.0.0.9 5000; then exit 1; fi
rm -- "${certs_dir}/linked.example"

# 使用生产重置函数与真实清单，路径映射到临时目录，不操作系统文件。
RESET_SCRIPT="${PROJECT_ROOT}/scripts/steps/reset/reset-kubernetes-node.sh"
log_error() { printf '%s\n' "$*" >&2; }
source <(awk '/^require_safe_work_dir "\$\{KF_K8S_HOME:-\}"/{exit} {print}' "${RESET_SCRIPT}" \
    | sed "s|/etc/containerd/|${TEST_ROOT}/|g; s|/var/lib/kubefoundry/managed-config|${KF_MANAGED_STATE_DIR}|g")
KF_K8S_HOME="${TEST_ROOT}/work"
preflight_replacement_manifest
restore_replacement_manifest
[ ! -e "${certs_dir}/verified.example/hosts.toml" ]
grep -Fqx '# user-owned configuration' "${certs_dir}/user.example/hosts.toml"
grep -Fqx 'user certificate' "${certs_dir}/selfsigned.example:5443/custom-ca.crt"
[ ! -e "${KF_MANAGED_STATE_DIR}" ]
printf '[PASS] 外部仓库协议、逐仓库 TLS、注入防护、幂等、所有权与重置清理通过\n'
