#!/bin/bash

set -o nounset -o pipefail

missing() { printf '[INFO] %s\n' "$1"; exit 10; }
[[ ":${PATH:-}:" == *:/usr/local/bin:* ]] || missing "PATH 缺少 /usr/local/bin"
for tool in swapon sysctl grep awk; do
    command -v "${tool}" >/dev/null 2>&1 || { printf '[ERROR] 验证工具不可用: %s\n' "${tool}" >&2; exit 20; }
done
for managed_file in \
    /etc/modules-load.d/kubefactory-k8s.conf \
    /etc/sysctl.d/99-kubefactory-k8s.conf \
    /etc/security/limits.d/99-kubefactory.conf \
    /etc/systemd/system/kubefactory-disable-swap.service; do
    [ -f "${managed_file}" ] || missing "KubeFactory 受管配置不存在: ${managed_file}"
    grep -Fqx '# Managed by KubeFactory v0.3.2' "${managed_file}" || \
        missing "KubeFactory 受管标记缺失: ${managed_file}"
done
[ -f /etc/resolv.conf ] || missing "/etc/resolv.conf 不存在或不是普通文件"
if grep -E '^[[:space:]]*nameserver[[:space:]]+[^[:space:]#;]+' /etc/resolv.conf >/dev/null; then
    :
else
    dns_status=$?
    if [ "${dns_status}" -ne 1 ]; then
        printf '[ERROR] 读取 /etc/resolv.conf 失败\n' >&2
        exit 20
    fi
    missing "/etc/resolv.conf 尚未配置 nameserver"
fi
[ -z "$(swapon --show --noheadings 2>/dev/null)" ] || missing "swap 仍处于启用状态"
for sysctl_key in net.ipv4.ip_forward net.bridge.bridge-nf-call-iptables net.bridge.bridge-nf-call-ip6tables; do
    if ! sysctl_value=$(sysctl -n "${sysctl_key}"); then
        printf '[ERROR] 读取内核参数失败: %s\n' "${sysctl_key}" >&2
        exit 20
    fi
    [ "${sysctl_value}" = 1 ] || missing "内核参数未生效: ${sysctl_key}=${sysctl_value}，期望 1"
done

if ! reserved_ports=$(sysctl -n net.ipv4.ip_local_reserved_ports); then
    printf '[ERROR] 读取内核参数失败: net.ipv4.ip_local_reserved_ports\n' >&2
    exit 20
fi
if ! missing_port=$(printf '%s\n' "${reserved_ports}" | awk -F, '
    {
        for (i = 1; i <= NF; i++) {
            split($i, bounds, "-")
            first = bounds[1] + 0
            last = (bounds[2] == "" ? first : bounds[2] + 0)
            if (first < 30000) first = 30000
            if (last > 32767) last = 32767
            for (port = first; port <= last; port++) covered[port] = 1
        }
    }
    END {
        for (port = 30000; port <= 32767; port++) {
            if (!(port in covered)) {
                print port
                exit
            }
        }
    }
'); then
    printf '[ERROR] 解析内核保留端口失败\n' >&2
    exit 20
fi
[ -z "${missing_port}" ] || \
    missing "内核参数未生效: net.ipv4.ip_local_reserved_ports=${reserved_ports}，未完整覆盖 30000-32767，首个缺失端口: ${missing_port}"

grep -qw overlay /proc/modules 2>/dev/null || missing "overlay 内核模块未加载"
grep -qw br_netfilter /proc/modules 2>/dev/null || missing "br_netfilter 内核模块未加载"
printf '[SUCCESS] 当前节点 Kubernetes 环境参数已就绪\n'
