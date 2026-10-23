#!/bin/bash

#===============================================================================
# 脚本名称：16-install-containerd.sh
# 功能：安装containerd
# 执行机器：所有节点执行
# 作者：KubeFactory Team
# 版本：1.1.0
# 环境变量依赖（由 exec_script_on_single_node 注入）：
#   ARCH        - 系统架构（amd64/arm64）
#   REGISTRY_IP - 镜像仓库IP地址
#   KF_REGISTRY_PORT/REGISTRY_PORT - 镜像仓库端口（默认5000）
#   CONTAINERD_ROOT - containerd 数据目录
#   KF_EXTERNAL_REGISTRIES - 外部仓库，每行为 address<TAB>skip_verify
#===============================================================================

set -o errexit -o nounset -o pipefail
source ./managed_config.sh

# 参数校验
if [[ -z "${ARCH:-}" ]]; then
    log_error "缺少环境变量 ARCH（系统架构）"
    exit 1
fi

if [[ -z "${REGISTRY_IP:-}" ]]; then
    log_error "缺少环境变量 REGISTRY_IP（镜像仓库 IP）"
    exit 1
fi

registry_port="${KF_REGISTRY_PORT:-${REGISTRY_PORT:-5000}}"
if ! [[ "${registry_port}" =~ ^[0-9]+$ ]] \
    || (( 10#${registry_port} < 1 || 10#${registry_port} > 65535 )); then
    log_error "镜像仓库端口无效（应为 1-65535）: ${registry_port}"
    exit 1
fi

if [[ -z "${CONTAINERD_ROOT:-}" ]]; then
    log_error "缺少环境变量 CONTAINERD_ROOT（containerd 数据目录）"
    exit 1
fi

kf_validate_external_registries "${REGISTRY_IP}" "${registry_port}" \
    || { log_error "外部镜像仓库参数无效、重复或与内置仓库冲突"; exit 1; }

log_info "开始安装containerd（架构: ${ARCH}）..."

# 所有控制节点执行
cd /tmp/k8s/02.container_runtime

# 解压containerd
tar Cxzvf /usr/local containerd-1.7.18-linux-${ARCH}.tar.gz

# 创建 containerd 自启 service，首次替换前保留受保护基线。
kf_install_replacement containerd.service /etc/systemd/system/containerd.service \
    containerd.service 0644 || { log_error "containerd service 存在未受管变更"; exit 1; }

# 安装runc
install -m 755 runcv1.3.3.${ARCH} /usr/local/sbin/runc

# 安装cni-plugins
mkdir -p /opt/cni/bin
tar Cxzvf /opt/cni/bin cni-plugins-linux-${ARCH}-v1.8.0.tgz

# 生成默认配置文件
mkdir -p /etc/containerd
containerd_config="$(mktemp)"
containerd_registry_config="$(mktemp)"
buildkit_config="$(mktemp)"
trap 'rm -f "${containerd_config}" "${containerd_registry_config}" "${buildkit_config}"' EXIT
cp config-1.7.18.toml "${containerd_config}"

# 配置 containerd 数据目录，避免使用镜像默认的 /var/lib/containerd。
mkdir -p "${CONTAINERD_ROOT}"
if ! grep -Eq '^[[:space:]]*root[[:space:]]*=' "${containerd_config}"; then
    log_error "containerd 配置模板缺少 root 字段"
    exit 1
fi
if ! sed -i -E "0,/^[[:space:]]*root[[:space:]]*=/s|^[[:space:]]*root[[:space:]]*=.*$|root = \"${CONTAINERD_ROOT}\"|" "${containerd_config}"; then
    log_error "containerd 数据目录配置写入失败"
    exit 1
fi
# 启用 CRI 的 hosts.toml 读取目录，不依赖安装介质模板中的默认值。
awk '
    /^[[:space:]]*\[/ {
        if (inside && !written) print "    config_path = \"/etc/containerd/certs.d\""
        inside = ($0 ~ /^[[:space:]]*\[plugins\."io\.containerd\.grpc\.v1\.cri"\.registry\][[:space:]]*$/)
        if (inside) found = 1
    }
    inside && /^[[:space:]]*config_path[[:space:]]*=/ {
        if (!written) print "    config_path = \"/etc/containerd/certs.d\""
        written = 1
        next
    }
    { print }
    END {
        if (inside && !written) print "    config_path = \"/etc/containerd/certs.d\""
        if (!found) print "\n[plugins.\"io.containerd.grpc.v1.cri\".registry]\n    config_path = \"/etc/containerd/certs.d\""
    }
' "${containerd_config}" > "${containerd_registry_config}"
mv -f -- "${containerd_registry_config}" "${containerd_config}"
kf_external_registry_auth_config >> "${containerd_config}" \
    || { log_error "外部镜像仓库认证参数无效或凭据未安全下发"; exit 1; }
if ! containerd --config "${containerd_config}" config dump >/dev/null 2>&1; then
    log_error "containerd 配置格式检查失败，请检查模板和仓库配置"
    exit 1
fi
kf_install_replacement "${containerd_config}" /etc/containerd/config.toml \
    containerd.config 0600 || { log_error "containerd 配置存在未受管变更"; exit 1; }

# 安装buildkit
tar Cxzvf /usr/local buildkit-v0.25.2.linux-${ARCH}.tar.gz

# 创建 buildkit 自启服务并启动
for buildkit_unit in buildkit.service buildkit.socket; do
    [ -f "${buildkit_unit}" ] || continue
    kf_install_replacement "${buildkit_unit}" "/etc/systemd/system/${buildkit_unit}" \
        "${buildkit_unit}" 0644 || { log_error "${buildkit_unit} 存在未受管变更"; exit 1; }
done

printf '%s\n' \
    '# Managed by KubeFactory v0.3.2' \
    "[registry.\"${REGISTRY_IP}:${registry_port}\"]" \
    '  http = true' \
    '  insecure = true' > "${buildkit_config}"
kf_install_replacement "${buildkit_config}" /etc/buildkit/buildkitd.toml \
    buildkit.config 0644 || { log_error "BuildKit 配置存在未受管变更"; exit 1; }

systemctl daemon-reload
# 重装时可能从直接监听切换为 --addr fd://，必须同时重建 service/socket。
buildkit_units=(buildkit.service)
if systemctl cat buildkit.socket >/dev/null 2>&1; then
    buildkit_units+=(buildkit.socket)
fi
if ! systemctl stop "${buildkit_units[@]}"; then
    log_error "停止旧 BuildKit 服务或 socket 失败，未继续启动"
    exit 1
fi
if [ "${#buildkit_units[@]}" -eq 2 ] && ! systemctl enable --now buildkit.socket; then
    log_error "BuildKit socket 启动失败"
    systemctl status buildkit.socket --no-pager -l >&2 || true
    journalctl -u buildkit.socket -b -n 60 --no-pager >&2 || true
    exit 1
fi
if ! systemctl enable buildkit.service --now; then
    log_error "BuildKit 服务启动失败，以下为服务状态和最近日志"
    systemctl status "${buildkit_units[@]}" --no-pager -l >&2 || true
    journalctl -u buildkit.service -b -n 60 --no-pager >&2 || true
    exit 1
fi

# 安装nerdctl
tar -zxf nerdctl-2.2.0-linux-${ARCH}.tar.gz
chmod +x nerdctl
mv nerdctl /usr/local/bin/

write_registry_hosts() {
    local target="$1" server="$2" temporary
    if [ "$(readlink -m -- "$(dirname "${target}")")" != "$(dirname "${target}")" ] \
        || ! kf_require_owned_or_absent "${target}"; then
        log_error "Registry 配置已存在且不属于 KubeFactory: ${target}"
        return 1
    fi
    mkdir -p -- "$(dirname "${target}")"
    temporary="${target}.tmp.$$"
    cat > "${temporary}" <<EOF
# Managed by KubeFactory v0.3.2
server = "http://${server}"

[host."http://${server}"]
  capabilities = ["pull", "resolve", "push"]
EOF
    chmod 0644 "${temporary}"
    mv -f "${temporary}" "${target}"
}

# 配置镜像仓库地址（使用 IP）
write_registry_hosts "/etc/containerd/certs.d/${REGISTRY_IP}:5000/hosts.toml" "${REGISTRY_IP}:5000"

# 配置镜像仓库地址（使用域名）
write_registry_hosts /etc/containerd/certs.d/registry:5000/hosts.toml registry:5000

kf_install_external_registries /etc/containerd/certs.d "${REGISTRY_IP}" "${registry_port}" \
    || { log_error "外部镜像仓库配置写入失败，可能存在未受管文件、用户修改或不安全路径"; exit 1; }

# 启动containerd
systemctl daemon-reload
containerd_was_active=0
if systemctl is-active --quiet containerd; then
    containerd_was_active=1
fi
systemctl enable --now containerd
if [ "${containerd_was_active}" -eq 1 ]; then
    systemctl restart containerd
fi

log_info "containerd安装完成"
log_info "已安装: containerd 1.7.18, runc 1.3.3, cni-plugins 1.8.0, buildkit 0.25.2, nerdctl 2.2.0"
