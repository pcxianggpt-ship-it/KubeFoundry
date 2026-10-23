#!/bin/bash

#===============================================================================
# 脚本名称：31-install-kubemate-ui.sh
# 功能：在主控节点安装 Kubemate 管理组件
# 作者：KubeFactory Team
# 版本：0.3.1
#===============================================================================

if [ -f "./phase3.sh" ]; then source "./phase3.sh"; else source "${PROJECT_ROOT}/scripts/lib/phase3.sh"; fi
phase3_init
: "${KF_PRIMARY_CONTROL_IP:?缺少主控制节点地址}"

kubemate_namespace="${KF_KUBEMATE_NAMESPACE:-kubemate-system}"
resource_dir=$(phase3_resource_path .)
crd_manifest="${resource_dir}/kubemate-crds.yml"
resource_manifest="${resource_dir}/kubemate-resources.yml"
publish_manifest="${resource_dir}/publish-kubemate.yaml"

[ -f "${KUBECONFIG}" ] || {
    log_error "Kubernetes 管理配置不存在: ${KUBECONFIG}"
    exit 1
}
[ -f "${resource_manifest}" ] || {
    log_error "Kubemate 资源清单不存在: ${resource_manifest}"
    exit 1
}
[ -f "${crd_manifest}" ] || {
    log_error "Kubemate CRD 清单不存在: ${crd_manifest}"
    exit 1
}
[ -f "${publish_manifest}" ] || {
    log_error "Kubemate 发布清单不存在: ${publish_manifest}"
    exit 1
}

: "${KF_K8S_HOME:?缺少 Kubernetes 工作目录}"
[ -d "${KF_K8S_HOME}" ] || {
    log_error "Kubernetes 工作目录不存在: ${KF_K8S_HOME}"
    exit 1
}
if ! disk_root=$(df -P "${KF_K8S_HOME}" 2>/dev/null | awk 'NR == 2 { print $NF; exit }'); then
    log_error "无法探测 Kubernetes 工作目录所在磁盘: ${KF_K8S_HOME}"
    exit 1
fi
[ -n "${disk_root}" ] || {
    log_error "Kubernetes 工作目录所在磁盘没有有效挂载点: ${KF_K8S_HOME}"
    exit 1
}

# 1. 使用管理节点 kubeconfig 幂等创建受管 ConfigMap。
configmap_manifest=$(mktemp)
kubectl create configmap kubemate-etc --namespace "${kubemate_namespace}" \
    --from-file=k8s_config.yml="${KUBECONFIG}" --dry-run=client -o yaml > "${configmap_manifest}"
phase3_apply_managed "${configmap_manifest}"

# 2. 仅修改任务资源副本中的 hostAliases IP 和 kubemate-application disk-root。
rendered=$(mktemp "${resource_manifest}.XXXXXX")
trap 'rm -f -- "${rendered}" "${configmap_manifest}"' EXIT
if ! awk -v control_ip="${KF_PRIMARY_CONTROL_IP}" -v disk_root="${disk_root}" '
    /^---[[:space:]]*($|#)/ {
        target_deployment = 0
        host_aliases = 0
        target_configmap = 0
        application_data = 0
    }
    /^[[:space:]]*name:[[:space:]]*kubemate-appx[[:space:]]*$/ {
        target_deployment = 1
    }
    /^[[:space:]]*name:[[:space:]]*kubemate-application[[:space:]]*$/ {
        target_configmap = 1
    }
    target_deployment && /^[[:space:]]*hostAliases:[[:space:]]*$/ {
        host_aliases = 1
    }
    target_deployment && host_aliases && /^[[:space:]]*-[[:space:]]*ip:[[:space:]]*/ && !replaced_host_alias {
        sub(/ip:[[:space:]]*.*/, "ip: " control_ip)
        replaced_host_alias = 1
    }
    target_configmap && /^[[:space:]]*application-docker\.yml:[[:space:]]*\|-([[:space:]]|$)/ {
        application_data = 1
    }
    target_configmap && application_data && /^[[:space:]]+disk-root:[[:space:]]*/ && !replaced_disk_root {
        match($0, /^[[:space:]]*/)
        print substr($0, 1, RLENGTH) "disk-root: " disk_root
        replaced_disk_root = 1
        next
    }
    { print }
    END { if (!replaced_host_alias || !replaced_disk_root) exit 42 }
' "${resource_manifest}" > "${rendered}"; then
    log_error "未找到 Kubemate 任务资源中的 hostAliases 或 kubemate-application disk-root 配置"
    exit 1
fi
mv -- "${rendered}" "${resource_manifest}"

# 3. 先安装并等待 CRD 可用，再部署依赖这些 CRD 的 Kubemate 资源。
phase3_apply_managed "${crd_manifest}"
crd_resources=$(kubectl get -f "${crd_manifest}" -o name)
[ -n "${crd_resources}" ] || {
    log_error "Kubemate CRD 清单未生成可等待资源"
    exit 1
}
while IFS= read -r crd_resource; do
    [ -z "${crd_resource}" ] || kubectl wait --for=condition=Established "${crd_resource}" \
        --timeout "${KF_CRD_TIMEOUT:-180s}"
done <<< "${crd_resources}"
# KMRole 使用与手动安装一致的客户端 apply，避免服务端字段合并改变 rights。
kubectl apply -f "${resource_manifest}"
kubectl label --overwrite -f "${resource_manifest}" \
    app.kubernetes.io/managed-by=kubefactory \
    "kubefactory.io/component-group=${KF_COMPONENT_GROUP_KEY:-kubemate}"
# ConfigMap 使用 subPath 挂载；配置内容变化时需更新 Pod 才会加载新值。
config_checksum=$(sha256sum "${resource_manifest}" | awk '{print $1}')
kubectl patch deployment kubemate-appx --namespace "${kubemate_namespace}" --type=merge \
    -p "{\"spec\":{\"template\":{\"metadata\":{\"annotations\":{\"kubefactory.io/config-sha256\":\"${config_checksum}\"}}}}}"
kubectl apply -f "${publish_manifest}"
kubectl label --overwrite -f "${publish_manifest}" \
    app.kubernetes.io/managed-by=kubefactory \
    "kubefactory.io/component-group=${KF_COMPONENT_GROUP_KEY:-kubemate}"
kubectl get daemonset log-download --namespace "${kubemate_namespace}" >/dev/null
kubectl rollout status daemonset/log-download --namespace "${kubemate_namespace}" \
    --timeout="${KF_ROLLOUT_TIMEOUT:-10m}"

log_success "Kubemate 管理组件安装命令执行完成"
