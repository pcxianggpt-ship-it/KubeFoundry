#!/bin/bash

#===============================================================================
# 脚本名称：49-install-minio.sh
# 功能：通过固定配置文件安装 MinIO Operator 和四节点 Tenant
# 作者：KubeFactory Team
# 版本：0.3.1
#===============================================================================

if [ -f "./phase3.sh" ]; then source "./phase3.sh"; else source "${PROJECT_ROOT}/scripts/lib/phase3.sh"; fi
phase3_init
resource_dir=$(phase3_resource_path .)
operator_manifest="${resource_dir}/minio-operator.yaml"
kustomization_file="${resource_dir}/kustomization.yaml"
tenant_manifest="${resource_dir}/tenant.yaml"
tenant_env="${resource_dir}/tenant.env"
[ -f "${operator_manifest}" ] || {
    log_error "MinIO Operator 清单不存在: ${operator_manifest}"
    exit 1
}
for required_file in "${kustomization_file}" "${tenant_manifest}" "${tenant_env}"; do
    [ -f "${required_file}" ] || {
        log_error "MinIO Tenant 配置文件不存在: ${required_file}"
        exit 1
    }
done
if grep -q 'CHANGE_ME_' "${tenant_env}"; then
    log_error "MinIO 凭据配置仍包含 CHANGE_ME_ 占位符: ${tenant_env}"
    exit 1
fi

: "${KF_MINIO_PVC_SIZE:=10Gi}"
: "${KF_MINIO_CPU_REQUEST:=250m}"
: "${KF_MINIO_CPU_LIMIT:=2}"
: "${KF_MINIO_MEMORY_REQUEST:=512Mi}"
: "${KF_MINIO_MEMORY_LIMIT:=4Gi}"

# 沿用 kubectl apply -k；在临时副本覆盖资源参数，不依赖 yq 或改写介质。
work_dir=$(mktemp -d)
trap 'rm -rf -- "${work_dir}"' EXIT
tenant_dir="${work_dir}/tenant"
mkdir -p "${tenant_dir}"
cp -a "${resource_dir}/." "${tenant_dir}/"
# 已保留的 Tenant 凭据可能已由用户轮换，重装不能用介质中的旧值覆盖。
# 仅查询归属和键是否存在，不读取、回显或复制 Secret 内容。
existing_secret=$(kubectl get secret kubemate-minio-env --namespace kubemate-system \
    --ignore-not-found -o go-template='{{.metadata.name}}|{{index .metadata.labels "app.kubernetes.io/managed-by"}}|{{with .metadata.labels}}{{ $new := index . "kubefactory.io/component-group" }}{{ $old := index . "kubefoundry.io/component-group" }}{{if and $new $old (ne $new $old)}}__conflict__{{else if eq (index . "app.kubernetes.io/managed-by") "kubefoundry"}}{{$old}}{{else}}{{$new}}{{end}}{{end}}|{{if index .data "config.env"}}present{{end}}') || {
    log_error "无法核对已有 MinIO Tenant Secret，禁止覆盖凭据"
    exit 1
}
if [ -n "${existing_secret}" ]; then
    # 兼容旧品牌 Secret，仍要求管理者、同品牌组件组和配置键完整匹配。
    { [ "${existing_secret}" = "kubemate-minio-env|kubefactory|${KF_COMPONENT_GROUP_KEY:-storage_observability}|present" ] \
        || [ "${existing_secret}" = "kubemate-minio-env|kubefoundry|${KF_COMPONENT_GROUP_KEY:-storage_observability}|present" ]; } || {
        log_error "已有 MinIO Tenant Secret 归属或配置键不匹配，禁止覆盖凭据"
        exit 1
    }
    awk '
        /^secretGenerator:/ { skip=1; next }
        skip && /^[^[:space:]#]/ { skip=0 }
        !skip { print }
    ' "${tenant_dir}/kustomization.yaml" > "${tenant_dir}/kustomization.preserved.yaml"
    mv -- "${tenant_dir}/kustomization.preserved.yaml" "${tenant_dir}/kustomization.yaml"
fi
cat >> "${tenant_dir}/kustomization.yaml" <<'EOF'

patches:
  - target:
      group: minio.min.io
      version: v2
      kind: Tenant
      name: kubemate-minio
    path: minio-resources-patch.yaml
EOF
cat > "${tenant_dir}/minio-resources-patch.yaml" <<EOF
- op: add
  path: /spec/pools/0/volumeClaimTemplate/spec/resources/requests/storage
  value: "${KF_MINIO_PVC_SIZE}"
- op: add
  path: /spec/pools/0/resources/requests/cpu
  value: "${KF_MINIO_CPU_REQUEST}"
- op: add
  path: /spec/pools/0/resources/limits/cpu
  value: "${KF_MINIO_CPU_LIMIT}"
- op: add
  path: /spec/pools/0/resources/requests/memory
  value: "${KF_MINIO_MEMORY_REQUEST}"
- op: add
  path: /spec/pools/0/resources/limits/memory
  value: "${KF_MINIO_MEMORY_LIMIT}"
EOF

minio_image="registry:5000/quay.io/minio/minio:RELEASE.2024-03-05T04-48-44Z"
phase3_registry_image_exists "${minio_image}" || {
    log_error "MinIO 私有仓库镜像缺失: ${minio_image}"
    exit 1
}

phase3_apply_managed "${operator_manifest}"
phase3_wait_rollout deployment minio-operator kubemate-system
kubectl wait --for=condition=Established crd/tenants.minio.min.io --timeout=120s

mapfile -t minio_nodes < <(kubectl get nodes \
    --selector='!node-role.kubernetes.io/control-plane,!node-role.kubernetes.io/master' \
    --no-headers 2>/dev/null | awk '{ print $1 }')
[ "${#minio_nodes[@]}" -ge 4 ] || {
    log_error "MinIO 四节点 Tenant 至少需要 4 个 Worker，当前: ${#minio_nodes[@]}"
    exit 1
}
kubectl get storageclass openebs-hostpath >/dev/null 2>&1 || {
    log_error "MinIO Tenant 所需 StorageClass 不存在: openebs-hostpath"
    exit 1
}
kubectl label nodes "${minio_nodes[@]:0:4}" kubefactory.io/minio=true --overwrite
# 只有仍使用旧调度键的既有 Tenant 才补充旧节点标记，新安装不写旧品牌。
legacy_minio_selector=$(kubectl get tenant kubemate-minio --namespace kubemate-system --ignore-not-found \
    -o jsonpath='{.spec.pools[*].nodeSelector.kubefoundry\.io/minio}')
if [ -n "${legacy_minio_selector}" ]; then
    kubectl label nodes "${minio_nodes[@]:0:4}" kubefoundry.io/minio=true --overwrite
fi
kubectl apply -k "${tenant_dir}"
kubectl label --overwrite -k "${tenant_dir}" \
    app.kubernetes.io/managed-by=kubefactory \
    kubefactory.io/component-group="${KF_COMPONENT_GROUP_KEY:-storage_observability}"

tenant_name="kubemate-minio"
namespace="kubemate-system"
timeout="${KF_MINIO_TIMEOUT:-10m}"
kubectl wait --for=jsonpath='{.status.currentState}'=Initialized \
    "tenant/${tenant_name}" --namespace "${namespace}" --timeout "${timeout}"
kubectl wait --for=condition=Ready pod \
    --selector "v1.min.io/tenant=${tenant_name}" --namespace "${namespace}" --timeout "${timeout}"
tenant_pods=$(kubectl get pods --selector "v1.min.io/tenant=${tenant_name}" \
    --namespace "${namespace}" --no-headers | wc -l)
[ "${tenant_pods}" -eq 4 ] || {
    log_error "MinIO Tenant Pod 数量不正确，期望 4，实际 ${tenant_pods}"
    exit 1
}
tenant_pvcs=$(kubectl get pvc --selector "v1.min.io/tenant=${tenant_name}" \
    --namespace "${namespace}" --no-headers 2>/dev/null || true)
[ "$(printf '%s\n' "${tenant_pvcs}" | awk 'NF && $2 == "Bound" { count++ } END { print count + 0 }')" -eq 4 ] || {
    log_error "MinIO Tenant PVC 未全部 Bound"
    exit 1
}
kubectl get service kubemate-minio-hl --namespace kubemate-system >/dev/null

log_success "MinIO Operator、四节点 Tenant、PVC、Pod 和服务已就绪"
