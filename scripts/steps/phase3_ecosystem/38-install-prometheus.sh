#!/bin/bash

#===============================================================================
# 脚本名称：38-install-prometheus.sh
# 功能：在主控制节点按介质目录顺序安装 Prometheus 监控组件
# 版本：0.3.1
#===============================================================================

if [ -f "./phase3.sh" ]; then source "./phase3.sh"; else source "${PROJECT_ROOT}/scripts/lib/phase3.sh"; fi
phase3_init

resource_dir=$(phase3_resource_path .)
prom_data_dir="${KF_K8S_HOME}/prom_data"

required_resources=(
    "promlocal-pv.yaml"
    "1-crd"
    "2-prometheusOperator"
    "3-prometheus"
    "4-nodeExporter"
    "5-kubeStateMetrics"
    "6-alertmanager"
    "7-kubernetesControlPlaneRule"
    "8-metrics-server-ha.yaml"
)

for resource in "${required_resources[@]}"; do
    [ -e "${resource_dir}/${resource}" ] || {
        log_error "Prometheus 安装资源不存在: ${resource_dir}/${resource}"
        exit 1
    }
done

mapfile -t worker_nodes < <(kubectl get nodes \
    -l '!node-role.kubernetes.io/control-plane,!node-role.kubernetes.io/master' \
    -o name)
[ "${#worker_nodes[@]}" -gt 0 ] || {
    log_error "未找到可用于部署 Prometheus 的工作节点"
    exit 1
}

kubectl label "${worker_nodes[@]}" kubefactory.io/prometheus=true --overwrite=true

# 兼容旧受管本地 PV：nodeAffinity 不可变，不能用新品牌调度键覆盖已有卷。
legacy_pvs=,
existing_pvs=$(kubectl get pv prom-4j-pv-0 prom-4j-pv-1 --ignore-not-found \
    -o go-template='{{range .items}}{{.metadata.name}}|{{index .metadata.labels "app.kubernetes.io/managed-by"}}|{{index .metadata.labels "kubefactory.io/component-group"}}|{{index .metadata.labels "kubefoundry.io/component-group"}}|{{range .spec.nodeAffinity.required.nodeSelectorTerms}}{{range .matchExpressions}}{{.key}},{{end}}{{end}}{{"\n"}}{{end}}')
while IFS='|' read -r pv_name manager component legacy_component affinity; do
    [ -n "${pv_name}" ] || continue
    { { [ "${manager}" = kubefactory ] && [ "${component}" = prometheus ]; } \
        || { [ "${manager}" = kubefoundry ] && [ "${legacy_component}" = prometheus ]; }; } \
        && { [ -z "${component}" ] || [ "${component}" = '<no value>' ] || [ "${component}" = prometheus ]; } \
        && { [ -z "${legacy_component}" ] || [ "${legacy_component}" = '<no value>' ] || [ "${legacy_component}" = prometheus ]; } || {
        log_error "Prometheus 本地 PV 不属于当前受管组件，禁止覆盖: ${pv_name}"; exit 1;
    }
    case ",${affinity}" in *',kubefoundry.io/prometheus,'*) legacy_pvs+="${pv_name}," ;; esac
done <<< "${existing_pvs}"
if [ "${legacy_pvs}" != , ]; then
    kubectl label "${worker_nodes[@]}" kubefoundry.io/prometheus=true --overwrite=true
fi
rendered_pv=$(mktemp)
trap 'rm -f -- "${rendered_pv}"' EXIT
sed -e "s|/data/prom_data|${prom_data_dir}|g" \
    -e 's|key: prom$|key: kubefactory.io/prometheus|' \
    -e 's|key: kubefoundry.io/prometheus$|key: kubefactory.io/prometheus|' \
    "${resource_dir}/promlocal-pv.yaml" | awk -v legacy="${legacy_pvs}" '
        /^  name: / { name=$2 }
        /key: kubefactory.io\/prometheus/ && index(legacy, "," name ",") {
            sub("kubefactory.io/prometheus", "kubefoundry.io/prometheus")
        }
        { print }
    ' > "${rendered_pv}"

phase3_apply_managed "${rendered_pv}"
phase3_apply_managed "${resource_dir}/1-crd"
phase3_apply_managed "${resource_dir}/2-prometheusOperator"
phase3_apply_managed "${resource_dir}/3-prometheus"
phase3_apply_managed "${resource_dir}/4-nodeExporter"
phase3_apply_managed "${resource_dir}/5-kubeStateMetrics"
phase3_apply_managed "${resource_dir}/6-alertmanager"
# Kubernetes 1.30 的 kubectl 不支持 wait --for=create，轮询 Operator 创建的 Service。
alertmanager_service_ready=false
for ((attempt = 0; attempt < 30; attempt++)); do
    if kubectl get service alertmanager-operated --namespace kubemate-system >/dev/null 2>&1; then
        alertmanager_service_ready=true
        break
    fi
    sleep 2
done
[ "${alertmanager_service_ready}" = true ] || {
    log_error "Alertmanager 无头 Service 未创建"
    exit 1
}
kubectl patch service alertmanager-operated --namespace kubemate-system \
    --type=merge -p '{"spec":{"publishNotReadyAddresses":true}}' >/dev/null || {
    log_error "Alertmanager 无头 Service 就绪地址配置失败"
    exit 1
}
phase3_apply_managed "${resource_dir}/7-kubernetesControlPlaneRule"
phase3_apply_managed "${resource_dir}/8-metrics-server-ha.yaml"

log_success "Prometheus 监控组件安装命令执行完成"
