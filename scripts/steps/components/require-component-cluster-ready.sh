#!/bin/bash

#===============================================================================
# 脚本名称：require-component-cluster-ready.sh
# 功能：在组件变更前验证基础集群 API 与节点实际就绪
# 作者：KubeFactory Team
# 版本：0.3.3
#===============================================================================

set -o errexit -o nounset -o pipefail
export KUBECONFIG="${KF_KUBECONFIG:-/etc/kubernetes/admin.conf}"
kubectl --request-timeout=30s get --raw=/readyz >/dev/null
kubectl --request-timeout=30s wait --for=condition=Ready nodes --all --timeout=60s >/dev/null
log_success "基础集群 API 与节点实际就绪"
