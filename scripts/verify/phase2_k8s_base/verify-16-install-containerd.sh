#!/bin/bash

set -o nounset -o pipefail
source ./managed_config.sh || exit 20

missing() { printf '[INFO] %s\n' "$1"; exit 10; }
[ -n "${KF_CONTAINERD_ROOT:-}" ] || { printf '[ERROR] 验证缺少运行参数: KF_CONTAINERD_ROOT\n' >&2; exit 20; }
command -v systemctl >/dev/null 2>&1 || { printf '[ERROR] 验证工具不可用: systemctl\n' >&2; exit 20; }
systemctl is-active --quiet containerd || missing "containerd 未运行"
systemctl is-active --quiet buildkit.service || missing "BuildKit 未运行"
for tool in runc nerdctl; do
    command -v "${tool}" >/dev/null 2>&1 || missing "容器运行时工具未安装: ${tool}"
done
command -v buildctl >/dev/null 2>&1 || missing "BuildKit 工具未安装: buildctl"
grep -Eq '^[[:space:]]*root[[:space:]]*=[[:space:]]*"'"${KF_CONTAINERD_ROOT}"'"' /etc/containerd/config.toml 2>/dev/null || missing "containerd 数据目录不匹配"
awk '
    /^[[:space:]]*\[/ { inside = ($0 ~ /^[[:space:]]*\[plugins\."io\.containerd\.grpc\.v1\.cri"\.registry\][[:space:]]*$/) }
    inside && /^[[:space:]]*config_path[[:space:]]*=[[:space:]]*"\/etc\/containerd\/certs\.d"[[:space:]]*$/ { found = 1 }
    END { exit(found ? 0 : 1) }
' /etc/containerd/config.toml 2>/dev/null || missing "containerd CRI 未启用仓库 hosts.toml 目录"
[ -n "${KF_REGISTRY_IP:-}" ] || { printf '[ERROR] 验证缺少运行参数: KF_REGISTRY_IP\n' >&2; exit 20; }
registry_port="${KF_REGISTRY_PORT:-${REGISTRY_PORT:-5000}}"
if ! [[ "${registry_port}" =~ ^[0-9]+$ ]] \
    || (( 10#${registry_port} < 1 || 10#${registry_port} > 65535 )); then
    printf '[ERROR] 验证镜像仓库端口无效（应为 1-65535）: %s\n' "${registry_port}" >&2
    exit 20
fi
buildkit_config=/etc/buildkit/buildkitd.toml
[ -f "${buildkit_config}" ] || missing "BuildKit 配置不存在: ${buildkit_config}"
grep -Fqx '# Managed by KubeFactory v0.3.2' "${buildkit_config}" || \
    missing "BuildKit 配置受管标记缺失"
grep -Fqx "[registry.\"${KF_REGISTRY_IP}:${registry_port}\"]" "${buildkit_config}" || \
    missing "BuildKit Registry 地址不匹配"
grep -Fqx '  http = true' "${buildkit_config}" || missing "BuildKit HTTP 配置未启用"
grep -Fqx '  insecure = true' "${buildkit_config}" || missing "BuildKit insecure 配置未启用"
for registry_config in \
    "/etc/containerd/certs.d/${KF_REGISTRY_IP}:5000/hosts.toml" \
    /etc/containerd/certs.d/registry:5000/hosts.toml; do
    [ -f "${registry_config}" ] || missing "containerd Registry 配置不存在: ${registry_config}"
    grep -Fqx '# Managed by KubeFactory v0.3.2' "${registry_config}" || \
        missing "containerd Registry 受管标记缺失: ${registry_config}"
done
manifest=/var/lib/kubefactory/managed-config/manifest.tsv
[ -f "${manifest}" ] || missing "containerd 配置基线清单不存在"
[ "$(stat -c '%a' "${manifest}" 2>/dev/null)" = 600 ] || missing "containerd 配置基线清单权限不安全"
grep -Fq $'containerd.config\t/etc/containerd/config.toml\t' "${manifest}" || \
    missing "containerd 配置基线记录缺失"
grep -Fq $'containerd.service\t/etc/systemd/system/containerd.service\t' "${manifest}" || \
    missing "containerd service 基线记录缺失"
grep -Fq $'buildkit.service\t/etc/systemd/system/buildkit.service\t' "${manifest}" || \
    missing "buildkit service 基线记录缺失"
grep -Fq $'buildkit.config\t/etc/buildkit/buildkitd.toml\t' "${manifest}" || \
    missing "BuildKit 配置基线记录缺失"
kf_verify_external_registries /etc/containerd/certs.d "${KF_REGISTRY_IP}" "${registry_port}" || \
    missing "外部镜像仓库配置、逐仓库证书校验或受管记录不匹配"
kf_verify_external_registry_auth /etc/containerd/config.toml || \
    missing "外部镜像仓库认证配置或文件权限不匹配"
printf '[SUCCESS] containerd、BuildKit 及受管数据目录已就绪\n'
