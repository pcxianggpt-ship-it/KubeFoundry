#!/bin/bash

set -o nounset -o pipefail

missing() { printf '[INFO] %s\n' "$1"; exit 10; }
error() { printf '[ERROR] %s\n' "$1" >&2; exit 20; }
kube() {
    local duration="$1"; shift
    timeout --foreground "${duration}" env KUBECONFIG="${KF_KUBECONFIG}" kubectl --request-timeout="${duration}" "$@"
    local status=$?
    case "${status}" in 124|137) printf '[ERROR] Kubernetes API 验证超时\n' >&2; exit 21 ;; esac
    return "${status}"
}

kubemate_namespace="${KF_KUBEMATE_NAMESPACE:-kubemate-system}"
[ -n "${KF_KUBECONFIG:-}" ] && [ -r "${KF_KUBECONFIG}" ] || error "Kubernetes 管理配置不可读"
[ -n "${KF_K8S_HOME:-}" ] || error "验证缺少运行参数: KF_K8S_HOME"
[ -d "${KF_K8S_HOME}" ] || error "Kubernetes 工作目录不存在: ${KF_K8S_HOME}"
if ! expected_disk_root=$(df -P "${KF_K8S_HOME}" 2>/dev/null | awk 'NR == 2 { print $NF; exit }'); then
    error "无法探测 Kubernetes 工作目录所在磁盘: ${KF_K8S_HOME}"
fi
[ -n "${expected_disk_root}" ] || error "Kubernetes 工作目录所在磁盘没有有效挂载点: ${KF_K8S_HOME}"

kube "${KF_VERIFY_COMMAND_TIMEOUT:-30s}" get --raw=/readyz >/dev/null 2>&1 || error "Kubernetes API 验证异常"
kube "${KF_VERIFY_COMMAND_TIMEOUT:-30s}" get configmap kubemate-etc -n "${kubemate_namespace}" >/dev/null 2>&1 || missing "Kubemate ConfigMap 不存在"
application_config=$(kube "${KF_VERIFY_COMMAND_TIMEOUT:-30s}" \
    get configmap kubemate-application -n "${kubemate_namespace}" \
    -o 'jsonpath={.data.application-docker\.yml}' 2>/dev/null) || \
    missing "Kubemate application ConfigMap 不存在"
if ! disk_root=$(printf '%s\n' "${application_config}" | awk '
    /^[[:space:]]*disk-root:[[:space:]]*/ {
        value = $0
        sub(/^[[:space:]]*disk-root:[[:space:]]*/, "", value)
        sub(/[[:space:]]+$/, "", value)
        print value
        exit
    }
'); then
    missing "Kubemate application ConfigMap 未包含嵌入的 disk-root"
fi
[ -n "${disk_root}" ] || missing "Kubemate application ConfigMap 未包含嵌入的 disk-root"
while [ "${disk_root}" != "/" ] && [[ "${disk_root}" == */ ]]; do
    disk_root="${disk_root%/}"
done
[ "${disk_root}" = "${expected_disk_root}" ] || missing "Kubemate disk-root 与工作目录挂载点不一致: 期望 ${expected_disk_root}，实际 ${disk_root}"
kube "${KF_VERIFY_COMMAND_TIMEOUT:-30s}" get kmrole deployment -n "${kubemate_namespace}" >/dev/null 2>&1 || missing "Kubemate deployment 角色不存在"
kube "${KF_VERIFY_COMMAND_TIMEOUT:-30s}" get deployment kubemate-appx -n "${kubemate_namespace}" >/dev/null 2>&1 || missing "Kubemate Deployment 不存在"
kube "${KF_VERIFY_ROLLOUT_TIMEOUT:-300s}" rollout status deployment/kubemate-appx --namespace "${kubemate_namespace}" --timeout="${KF_VERIFY_ROLLOUT_TIMEOUT:-300s}" >/dev/null 2>&1 || missing "Kubemate Deployment 未就绪"
kube "${KF_VERIFY_COMMAND_TIMEOUT:-30s}" get service kubemate-app -n "${kubemate_namespace}" >/dev/null 2>&1 || missing "Kubemate Service 不存在"
kube "${KF_VERIFY_COMMAND_TIMEOUT:-30s}" get daemonset log-download -n "${kubemate_namespace}" >/dev/null 2>&1 || missing "log-download DaemonSet 不存在"
kube "${KF_VERIFY_ROLLOUT_TIMEOUT:-300s}" rollout status daemonset/log-download --namespace "${kubemate_namespace}" --timeout="${KF_VERIFY_ROLLOUT_TIMEOUT:-300s}" >/dev/null 2>&1 || missing "log-download DaemonSet 未就绪"
printf '[SUCCESS] Kubemate 管理组件已就绪\n'
