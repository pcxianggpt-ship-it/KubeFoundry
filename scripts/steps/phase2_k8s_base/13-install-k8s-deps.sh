#!/bin/bash

#===============================================================================
# 脚本名称：13-install-k8s-deps.sh
# 功能：仅从本节点的 KubeFactory 离线仓库安装 Kubernetes 依赖
# 执行机器：所有控制平面和所有工作节点安装
# 作者：KubeFactory Team
# 版本：1.0.0
#===============================================================================

PACKAGES="cri-tools kubeadm kubectl kubelet kubernetes-cni nfs-utils"

if [ -z "${KF_NODE_IP:-}" ] || [ -z "${KF_PRIMARY_CONTROL_IP:-}" ]; then
    log_error "缺少节点 IP 或主控制节点 IP，无法选择 Kubernetes 离线仓库"
    exit 1
fi

if [ "${KF_NODE_IP}" = "${KF_PRIMARY_CONTROL_IP}" ]; then
    repo_id="k8s-yum"
    repo_config="${KF_YUM_LOCAL_REPO_CONFIG:-/etc/yum.repos.d/k8s.repo}"
else
    repo_id="k8s-repo"
    repo_config="${KF_YUM_HTTP_REPO_CONFIG:-/etc/yum.repos.d/k8s-http.repo}"
fi

if [ ! -f "${repo_config}" ] || ! grep -Fqx '# Managed by KubeFactory v0.3.2' "${repo_config}" \
    || ! grep -Fqx "[${repo_id}]" "${repo_config}"; then
    log_error "缺少有效的 KubeFactory 仓库 ${repo_id}，请检查 ${repo_config}"
    exit 1
fi
log_info "从离线仓库 ${repo_id} 安装 Kubernetes 依赖"

FAIL_LIST=""
for pkg in $PACKAGES; do
    if yum -y --disablerepo='*' --enablerepo="${repo_id}" install "${pkg}"; then
        log_success "${pkg} 安装成功"
    else
        log_error "从 ${repo_id} 安装 ${pkg} 失败，请检查上方 YUM 错误及离线包依赖"
        FAIL_LIST="${FAIL_LIST} ${pkg}"
    fi
done

if [ -n "$FAIL_LIST" ]; then
    log_error "以下包安装失败:${FAIL_LIST}"
    log_error "请执行 yum --disablerepo='*' --enablerepo='${repo_id}' list --showduplicates${FAIL_LIST} 检查可用版本"
    exit 1
fi

# 启用kubelet服务
if ! systemctl enable kubelet; then
    log_error "kubelet enable 失败"
    exit 1
fi
log_success "kubelet 已设置为开机自启"

log_success "K8s依赖包安装完成"
log_info "已安装: ${PACKAGES}"
