#!/bin/bash

#===============================================================================
# 脚本名称：43-install-redis-sentinel.sh
# 功能：使用冻结的 Bitnami Chart 离线部署 Redis Sentinel
# 作者：KubeFactory Team
# 版本：1.0.0
#===============================================================================

if [ -f "./phase3.sh" ]; then source "./phase3.sh"; else source "${PROJECT_ROOT}/scripts/lib/phase3.sh"; fi
phase3_init

set +x
[ -n "${KF_REDIS_PASSWORD_FILE:-}" ] && [ -f "${KF_REDIS_PASSWORD_FILE}" ] \
    && [ ! -L "${KF_REDIS_PASSWORD_FILE}" ] && [ -r "${KF_REDIS_PASSWORD_FILE}" ] \
    && [ -s "${KF_REDIS_PASSWORD_FILE}" ] || {
    log_error "Redis 密码必填，密码配置文件未提供、不可读或为空"
    exit 1
}
grep -q '[^[:space:]]' "${KF_REDIS_PASSWORD_FILE}" || {
    log_error "Redis 密码不能仅包含空白"
    exit 1
}
configured_password_data=$(base64 < "${KF_REDIS_PASSWORD_FILE}" | tr -d '\n')

namespace=redis-sentinel
release=redis
secret=redis-auth
chart=$(phase3_resource_path redis-28.0.12.tgz)
values=$(phase3_resource_path values-sentinel.yaml)

for file in "${chart}" "${values}"; do
    [ -f "${file}" ] || { log_error "Redis 离线介质缺失: ${file}"; exit 1; }
done

# 兼容识别两个旧品牌 release；数据卷布局无法证明可原地迁移时必须阻断，不能双装。
for legacy_release in kubefactory-redis kubefoundry-redis; do
    if helm status "${legacy_release}" --namespace "${namespace}" >/dev/null 2>&1; then
        log_error "检测到旧 Redis release ${legacy_release}，请先完成数据迁移或重置后再安装新命名版本"
        exit 1
    fi
done

storage_class=${KF_REDIS_STORAGE_CLASS:-localpath}
[[ "${storage_class}" =~ ^[a-z0-9]([-a-z0-9.]*[a-z0-9])?$ ]] \
    && kubectl get storageclass "${storage_class}" >/dev/null 2>&1 || {
    log_error "Redis Sentinel 所需 StorageClass 不存在: ${storage_class}"
    exit 1
}

work_dir=$(mktemp -d)
trap 'rm -rf -- "${work_dir}"' EXIT
rendered_values="${work_dir}/values-sentinel.yaml"
sed "s|localpath|${storage_class}|g" "${values}" > "${rendered_values}"

phase3_ensure_namespace "${namespace}"

if kubectl get secret "${secret}" --namespace "${namespace}" >/dev/null 2>&1; then
    managed_by=$(kubectl get secret "${secret}" --namespace "${namespace}" \
        -o jsonpath='{.metadata.labels.app\.kubernetes\.io/managed-by}')
    component_group=$(kubectl get secret "${secret}" --namespace "${namespace}" \
        -o jsonpath='{.metadata.labels.kubefactory\.io/component-group}')
    # 旧品牌 Secret 可以同值复用，不重新生成密码或覆盖已有凭据。
    legacy_component_group=$(kubectl get secret "${secret}" --namespace "${namespace}" \
        -o jsonpath='{.metadata.labels.kubefoundry\.io/component-group}')
    password_data=$(kubectl get secret "${secret}" --namespace "${namespace}" \
        -o jsonpath='{.data.redis-password}')
    { { [ "${managed_by}" = kubefactory ] && [ "${component_group}" = redis_sentinel ]; } \
        || { [ "${managed_by}" = kubefoundry ] && [ "${legacy_component_group}" = redis_sentinel ]; }; } \
        && { [ -z "${component_group}" ] || [ "${component_group}" = redis_sentinel ]; } \
        && { [ -z "${legacy_component_group}" ] || [ "${legacy_component_group}" = redis_sentinel ]; } \
        && [ -n "${password_data}" ] || {
            log_error "Redis 密码 Secret 已存在但不属于 KubeFactory 或缺少 redis-password"
            exit 1
        }
    if [ "${password_data}" != "${configured_password_data}" ]; then
        log_error "已有 Redis 密码与配置不一致，请先重置 Redis 组件；不支持在线改密"
        exit 1
    fi
else
    umask 077
    secret_manifest="${work_dir}/redis-secret.yaml"
    password_data=${configured_password_data}
    cat > "${secret_manifest}" <<EOF
apiVersion: v1
kind: Secret
metadata:
  name: ${secret}
  namespace: ${namespace}
  labels:
    app.kubernetes.io/managed-by: kubefactory
    kubefactory.io/component-group: redis_sentinel
type: Opaque
data:
  redis-password: ${password_data}
EOF
    unset password_data
    chmod 0600 "${secret_manifest}"
    # kubectl 的失败输出可能包含 Secret 内容，不写入安装日志。
    if ! kubectl apply --server-side --field-manager=kubefactory --force-conflicts \
            -f "${secret_manifest}" >"${work_dir}/secret-apply.log" 2>&1; then
        log_error "Redis 密码 Secret 创建失败，请检查 Kubernetes API 和资源权限"
        exit 1
    fi
    rm -f -- "${secret_manifest}"
fi
unset configured_password_data password_data

export KF_HELM_ATOMIC=1
phase3_helm_upgrade "${release}" "${namespace}" "${chart}" -f "${rendered_values}"
log_success "Redis Sentinel 安装命令执行完成"
