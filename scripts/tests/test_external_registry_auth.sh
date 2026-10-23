#!/bin/bash

#===============================================================================
# 脚本名称：test_external_registry_auth.sh
# 功能：验证外部仓库 CRI 认证配置、敏感文件权限、输入校验与受管还原
# 作者：KubeFoundry Team
# 版本：0.3.3
#===============================================================================

set -euo pipefail
PROJECT_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TEST_ROOT="$(mktemp -d)"
trap 'rm -rf -- "${TEST_ROOT}"' EXIT
export KF_MANAGED_STATE_DIR="${TEST_ROOT}/state"
source "${PROJECT_ROOT}/scripts/lib/managed_config.sh"
export KF_EXTERNAL_REGISTRIES=$'https://private.example:5443\ttrue\ttrue\nhttp://public.example:5001\tfalse'
kf_validate_external_registries 10.0.0.9 5000
export KF_EXTERNAL_REGISTRY_AUTH_FILE="${TEST_ROOT}/auth"
auth="$(printf '%s' 'robot$user:pass:"$ with spaces' | base64 | tr -d '\n')"
printf 'private.example:5443\t%s\n' "${auth}" > "${KF_EXTERNAL_REGISTRY_AUTH_FILE}"
chmod 0600 "${KF_EXTERNAL_REGISTRY_AUTH_FILE}"
config="${TEST_ROOT}/containerd.toml"
printf '%s\n' 'version = 2' '[plugins."io.containerd.grpc.v1.cri".registry]' \
    '  config_path = "/etc/containerd/certs.d"' > "${config}"
kf_external_registry_auth_config >> "${config}"
chmod 0600 "${config}"
kf_verify_external_registry_auth "${config}"
grep -Fqx '[plugins."io.containerd.grpc.v1.cri".registry.configs."private.example:5443".auth]' "${config}"
! grep -Fq 'public.example' "${config}"
! grep -Fq 'robot$user' "${config}"
! grep -Fq 'Authorization' "${config}"

# 认证文件或目标权限不安全，以及凭据缺失/重复/串仓库/非法编码时均失败关闭。
chmod 0644 "${KF_EXTERNAL_REGISTRY_AUTH_FILE}"
if kf_verify_external_registry_auth "${config}"; then exit 1; fi
chmod 0600 "${KF_EXTERNAL_REGISTRY_AUTH_FILE}"
chmod 0644 "${config}"
if kf_verify_external_registry_auth "${config}"; then exit 1; fi
chmod 0600 "${config}"
cp "${KF_EXTERNAL_REGISTRY_AUTH_FILE}" "${TEST_ROOT}/auth.original"
for bad in '' \
    $'private.example:5443\t%%%' \
    $'unknown.example\tdTpw' \
    $'public.example:5001\tdTpw' \
    $'private.example:5443\tdTpw\textra' \
    $'private.example:5443\tdTpw\nprivate.example:5443\tdTpw' \
    $'private.example:5443\tYQ==' \
    $'private.example:5443\tdTo=' \
    $'private.example:5443\tdTpwCg=='; do
    printf '%s\n' "${bad}" > "${KF_EXTERNAL_REGISTRY_AUTH_FILE}"
    if kf_external_registry_auth_config > /dev/null; then
        printf '[FAIL] 接受无效仓库认证文件\n' >&2
        exit 1
    fi
done
cp "${TEST_ROOT}/auth.original" "${KF_EXTERNAL_REGISTRY_AUTH_FILE}"
unset KF_EXTERNAL_REGISTRY_AUTH_FILE
if kf_external_registry_auth_config >/dev/null; then exit 1; fi
export KF_EXTERNAL_REGISTRY_AUTH_FILE="${TEST_ROOT}/auth.link"
ln -s "${TEST_ROOT}/auth.original" "${KF_EXTERNAL_REGISTRY_AUTH_FILE}"
if kf_external_registry_auth_config >/dev/null; then exit 1; fi
export KF_EXTERNAL_REGISTRY_AUTH_FILE="${TEST_ROOT}/auth"

# 取消认证之后不能继续复用旧认证段，匿名配置依旧兼容旧两列格式。
export KF_EXTERNAL_REGISTRIES=$'https://private.example:5443\ttrue\nhttp://public.example:5001\tfalse'
kf_validate_external_registries 10.0.0.9 5000
unset KF_EXTERNAL_REGISTRY_AUTH_FILE
[ -z "$(kf_external_registry_auth_config)" ]
if kf_verify_external_registry_auth "${config}"; then exit 1; fi

# 沿用 containerd.config 的安全基线，不把认证值写入受管清单。
printf '%s\n' '# original configuration' > "${TEST_ROOT}/target.toml"
kf_install_replacement "${config}" "${TEST_ROOT}/target.toml" containerd.config 0600
[ "$(stat -c '%a' "${TEST_ROOT}/target.toml")" = 600 ]
[ "$(stat -c '%a' "${KF_MANAGED_STATE_DIR}/baseline/containerd.config")" = 600 ]
! grep -Fq "${auth}" "${KF_MANAGED_MANIFEST}"
printf '[PASS] 外部仓库 CRI 认证、权限、缺失/重复/注入防护及安全基线通过\n'
