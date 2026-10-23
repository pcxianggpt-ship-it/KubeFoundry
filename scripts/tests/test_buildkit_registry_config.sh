#!/bin/bash

set -o errexit -o nounset -o pipefail

PROJECT_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
INSTALL_SCRIPT="${PROJECT_ROOT}/scripts/steps/phase2_k8s_base/16-install-containerd.sh"
VERIFY_SCRIPT="${PROJECT_ROOT}/scripts/verify/phase2_k8s_base/verify-16-install-containerd.sh"
RESET_SCRIPT="${PROJECT_ROOT}/scripts/steps/reset/reset-kubernetes-node.sh"
RESET_VERIFY_SCRIPT="${PROJECT_ROOT}/scripts/verify/reset/verify-reset-kubernetes-node.sh"
TEST_ROOT="$(mktemp -d)"
trap 'rm -rf -- "${TEST_ROOT}"' EXIT

bash -n "${INSTALL_SCRIPT}" "${VERIFY_SCRIPT}" "${RESET_SCRIPT}" "${RESET_VERIFY_SCRIPT}"

grep -Fq 'registry_port="${KF_REGISTRY_PORT:-${REGISTRY_PORT:-5000}}"' "${INSTALL_SCRIPT}"
grep -Fq '"[registry.\"${REGISTRY_IP}:${registry_port}\"]"' "${INSTALL_SCRIPT}"
grep -Fq '10#${registry_port} < 1 || 10#${registry_port} > 65535' "${INSTALL_SCRIPT}"
grep -Fq '镜像仓库端口无效（应为 1-65535）' "${INSTALL_SCRIPT}"
grep -Fq "'  http = true'" "${INSTALL_SCRIPT}"
grep -Fq "'  insecure = true'" "${INSTALL_SCRIPT}"
grep -Fq 'kf_install_replacement "${buildkit_config}" /etc/buildkit/buildkitd.toml' \
    "${INSTALL_SCRIPT}"
buildkit_config_line=$(grep -nF \
    'kf_install_replacement "${buildkit_config}" /etc/buildkit/buildkitd.toml' \
    "${INSTALL_SCRIPT}" | cut -d: -f1)
buildkit_start_line=$(grep -nF 'systemctl enable buildkit.service --now' "${INSTALL_SCRIPT}" | cut -d: -f1)
[ "${buildkit_config_line}" -lt "${buildkit_start_line}" ]
bash "${PROJECT_ROOT}/scripts/tests/test_buildkit_service_activation.sh"

grep -Fq 'buildkit.config\t/etc/buildkit/buildkitd.toml\t' "${VERIFY_SCRIPT}"
grep -Fq 'systemctl is-active --quiet buildkit.service || missing "BuildKit 未运行"' "${VERIFY_SCRIPT}"
grep -Fq 'command -v buildctl >/dev/null 2>&1 || missing "BuildKit 工具未安装: buildctl"' "${VERIFY_SCRIPT}"
grep -Fq 'registry_port="${KF_REGISTRY_PORT:-${REGISTRY_PORT:-5000}}"' "${VERIFY_SCRIPT}"
grep -Fq 'grep -Fqx "[registry.\"${KF_REGISTRY_IP}:${registry_port}\"]"' "${VERIFY_SCRIPT}"
grep -Fq '10#${registry_port} < 1 || 10#${registry_port} > 65535' "${VERIFY_SCRIPT}"
grep -Fq "grep -Fqx '  http = true'" "${VERIFY_SCRIPT}"
grep -Fq "grep -Fqx '  insecure = true'" "${VERIFY_SCRIPT}"
grep -Fq '/etc/buildkit/buildkitd.toml' "${RESET_SCRIPT}"
grep -Fq 'assert_no_managed_file /etc/buildkit/buildkitd.toml' "${RESET_VERIFY_SCRIPT}"

PORT_VALIDATION_BLOCK="${TEST_ROOT}/port-validation.sh"
BUILDKIT_RENDER_BLOCK="${TEST_ROOT}/buildkit-render.sh"
awk '
    /^registry_port=/ { capture = 1 }
    capture { print }
    capture && $0 == "fi" { exit }
' "${INSTALL_SCRIPT}" > "${PORT_VALIDATION_BLOCK}"
awk '
    /printf/ && !capture { capture = 1 }
    capture && /^kf_install_replacement/ { exit }
    capture { print }
' "${INSTALL_SCRIPT}" > "${BUILDKIT_RENDER_BLOCK}"
[ -s "${PORT_VALIDATION_BLOCK}" ]
[ -s "${BUILDKIT_RENDER_BLOCK}" ]

log_error() { :; }
export -f log_error
source <(awk '/^require_safe_work_dir "\$\{KF_K8S_HOME:-\}"/{exit} {print}' "${RESET_SCRIPT}")
manifest_target_allowed /etc/buildkit/buildkitd.toml
source <(awk '/^require_safe_work_dir "\$\{KF_K8S_HOME:-\}"/{exit} {print}' "${RESET_VERIFY_SCRIPT}")
unmanaged_config="${TEST_ROOT}/unmanaged-buildkitd.toml"
managed_config="${TEST_ROOT}/managed-buildkitd.toml"
printf '%s\n' '# user-owned BuildKit config' > "${unmanaged_config}"
printf '%s\n' '# Managed by KubeFactory v0.3.2' > "${managed_config}"
assert_no_managed_file "${unmanaged_config}"
if (assert_no_managed_file "${managed_config}"); then
    printf '[FAIL] 重置验证错误接受受管 BuildKit 配置\n' >&2
    exit 1
fi

export KF_MANAGED_STATE_DIR="${TEST_ROOT}/state"
source "${PROJECT_ROOT}/scripts/lib/managed_config.sh"

run_port_validation() {
    local kf_port="$1" legacy_port="$2"
    (
        if [ "${kf_port}" = unset ]; then
            unset KF_REGISTRY_PORT
        else
            export KF_REGISTRY_PORT="${kf_port}"
        fi
        if [ "${legacy_port}" = unset ]; then
            unset REGISTRY_PORT
        else
            export REGISTRY_PORT="${legacy_port}"
        fi
        source "${PORT_VALIDATION_BLOCK}"
        printf '%s\n' "${registry_port}"
    )
}

render_from_install() {
    local registry_ip="$1" registry_port="$2" target="$3"
    (
        REGISTRY_IP="${registry_ip}"
        registry_port="${registry_port}"
        buildkit_config="${target}"
        export REGISTRY_IP
        source "${BUILDKIT_RENDER_BLOCK}"
    )
}

check_config_for_ip() {
    local label="$1" registry_ip="$2" registry_port="$3"
    local state_dir="${TEST_ROOT}/${label}-state"
    local target="${TEST_ROOT}/${label}/etc/buildkit/buildkitd.toml"
    local source_file="${TEST_ROOT}/${label}.toml"
    local expected="${TEST_ROOT}/${label}.expected"
    mkdir -p "$(dirname "${target}")"
    export KF_MANAGED_STATE_DIR="${state_dir}"
    export KF_MANAGED_MANIFEST="${state_dir}/manifest.tsv"

    render_from_install "${registry_ip}" "${registry_port}" "${source_file}"
    cp "${source_file}" "${expected}"
    kf_install_replacement "${source_file}" "${target}" buildkit.config 0644
    cmp -s "${expected}" "${target}"
    grep -Fqx "[registry.\"${registry_ip}:${registry_port}\"]" "${target}"
    grep -Fqx '  http = true' "${target}"
    grep -Fqx '  insecure = true' "${target}"

    ! grep -Fq 'http://' "${target}"
    [ "$(wc -l < "${KF_MANAGED_MANIFEST}")" -eq 1 ]

    kf_install_replacement "${source_file}" "${target}" buildkit.config 0644
    [ "$(wc -l < "${KF_MANAGED_MANIFEST}")" -eq 1 ]
    cmp -s "${expected}" "${target}"

    printf '%s\n' '# user changed BuildKit config' > "${target}"
    if kf_install_replacement "${source_file}" "${target}" buildkit.config 0644; then
        printf '[FAIL] %s:%s 未拒绝用户修改后的 BuildKit 配置\n' "${registry_ip}" "${registry_port}" >&2
        exit 1
    fi
    grep -Fqx '# user changed BuildKit config' "${target}"
}

[ "$(run_port_validation unset unset)" = 5000 ]
[ "$(run_port_validation 5443 5111)" = 5443 ]
if run_port_validation 0 unset >/dev/null 2>&1; then
    printf '[FAIL] 端口 0 未被生产校验拒绝\n' >&2
    exit 1
fi
if run_port_validation 65536 unset >/dev/null 2>&1; then
    printf '[FAIL] 端口 65536 未被生产校验拒绝\n' >&2
    exit 1
fi
if run_port_validation invalid unset >/dev/null 2>&1; then
    printf '[FAIL] 非数字端口未被生产校验拒绝\n' >&2
    exit 1
fi

check_config_for_ip default 10.0.0.10 5000
check_config_for_ip custom 172.16.8.9 5443

printf '[PASS] BuildKit Registry 配置、幂等写入、冲突保护和重置所有权检查通过\n'
