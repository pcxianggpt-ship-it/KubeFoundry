#!/bin/bash

#===============================================================================
# 脚本名称：verify-uninstall-component.sh
# 功能：验证单组件受管运行资源已移除，保留数据不视为失败
# 作者：KubeFactory Team
# 版本：0.3.3
#===============================================================================

set -o errexit -o nounset -o pipefail
trap 'exit 20' ERR
export KUBECONFIG="${KF_KUBECONFIG:-/etc/kubernetes/admin.conf}"
group="${KF_COMPONENT_GROUP_KEY:-}"
case "${group}" in nfs|kubemate|traefik|storage_observability|prometheus|redis_sentinel) ;; *) exit 20 ;; esac
namespace=kubemate-system
[ "${group}" != redis_sentinel ] || namespace=redis-sentinel
# Helm 子资源、Operator 生成的工作负载不一定带受管标签，必须同时检查 release 和 UID 链。
declare -A releases=() owned=() kinds=() owners=() names=()
case "${group}" in
    nfs) expected_releases=(nfs-subdir-external-provisioner) ;;
    storage_observability) expected_releases=(loki alloy) ;;
    redis_sentinel) expected_releases=(redis kubefactory-redis kubefoundry-redis) ;;
    *) expected_releases=() ;;
esac
list_args=(list --namespace "${namespace}" --short)
case "$(helm version --short)" in
    v3.*) list_args+=(--all) ;;
    v4.*) ;;
    *) printf '[ERROR] 不支持的 Helm 主版本\n' >&2; exit 20 ;;
esac
release_list=$(helm "${list_args[@]}")
for release in "${expected_releases[@]}"; do
    if ! printf '%s\n' "${release_list}" | grep -Fx "${release}" >/dev/null; then continue; fi
    metadata=$(helm get metadata "${release}" --namespace "${namespace}" -o json)
    # 兼容旧品牌受管 release；管理者与同品牌组件标签必须同时匹配。
    metadata_owned=false
    for brand in kubefactory kubefoundry; do
        if printf '%s\n' "${metadata}" | grep -Eq '"app.kubernetes.io/managed-by"[[:space:]]*:[[:space:]]*"'"${brand}"'"' \
                && printf '%s\n' "${metadata}" | grep -Eq '"'"${brand}"'\.io/component-group"[[:space:]]*:[[:space:]]*"'"${group}"'"'; then
            metadata_owned=true
        fi
        if printf '%s\n' "${metadata}" | grep -Eq '"'"${brand}"'\.io/component-group"[[:space:]]*:[[:space:]]*"[^"]+"' \
                && ! printf '%s\n' "${metadata}" | grep -Eq '"'"${brand}"'\.io/component-group"[[:space:]]*:[[:space:]]*"'"${group}"'"'; then
            printf '[ERROR] Helm release 新旧组件标签冲突\n' >&2
            exit 20
        fi
    done
    if [ "${metadata_owned}" != true ]; then
        printf '[ERROR] Helm release 归属不匹配\n' >&2; exit 20
    fi
    releases["${release}"]=1
done
# 兼容旧资源标签；新旧组件组冲突时输出冲突标记并拒绝接管。
template='{{range .items}}{{.kind}}|{{.metadata.name}}|{{.metadata.uid}}|{{with .metadata.labels}}{{index . "app.kubernetes.io/managed-by"}}{{end}}|{{with .metadata.labels}}{{ $new := index . "kubefactory.io/component-group" }}{{ $old := index . "kubefoundry.io/component-group" }}{{if and $new $old (ne $new $old)}}__conflict__{{else if eq (index . "app.kubernetes.io/managed-by") "kubefoundry"}}{{$old}}{{else}}{{$new}}{{end}}{{end}}|{{with .metadata.annotations}}{{index . "meta.helm.sh/release-name"}}{{end}}|{{with .metadata.annotations}}{{index . "meta.helm.sh/release-namespace"}}{{end}}|{{range .metadata.ownerReferences}}{{.uid}},{{end}}{{"\n"}}{{end}}'
resource_types='deployments.apps,statefulsets.apps,daemonsets.apps,replicasets.apps,replicationcontrollers,pods,jobs.batch,cronjobs.batch,services,endpoints,ingresses.networking.k8s.io,networkpolicies.networking.k8s.io,horizontalpodautoscalers.autoscaling,poddisruptionbudgets.policy'
inventory=$(kubectl --request-timeout=30s get "${resource_types}" --namespace "${namespace}" -o "go-template=${template}")
available=$(kubectl --request-timeout=30s api-resources --verbs=list --namespaced=true -o name)
for custom in tenants.minio.min.io prometheuses.monitoring.coreos.com alertmanagers.monitoring.coreos.com; do
    if printf '%s\n' "${available}" | grep -Fx "${custom}" >/dev/null; then
        custom_inventory=$(kubectl --request-timeout=30s get "${custom}" --namespace "${namespace}" -o "go-template=${template}")
        inventory+=$'\n'"${custom_inventory}"
    fi
done
while IFS='|' read -r kind name uid manager component release release_ns owner_uids; do
    [ -n "${uid}" ] || continue
    kinds["${uid}"]="${kind}"; names["${uid}"]="${name}"; owners["${uid}"]="${owner_uids}"
    if { { [ "${manager}" = kubefactory ] || [ "${manager}" = kubefoundry ]; } && [ "${component}" = "${group}" ]; } \
            || { [ -n "${release}" ] && [ "${release_ns}" = "${namespace}" ] && [ -n "${releases[${release}]:-}" ]; }; then
        owned["${uid}"]=1
    fi
done <<< "${inventory}"
changed=1
while [ "${changed}" -eq 1 ]; do
    changed=0
    for uid in "${!kinds[@]}"; do
        [ -z "${owned[${uid}]:-}" ] || continue
        IFS=',' read -r -a owner_list <<< "${owners[${uid}]}"
        for owner in "${owner_list[@]}"; do
            if [ -n "${owner}" ] && [ -n "${owned[${owner}]:-}" ]; then owned["${uid}"]=1; changed=1; break; fi
        done
    done
done
for uid in "${!owned[@]}"; do
    case "${kinds[${uid}]}" in Tenant|Prometheus|Alertmanager) continue ;; esac
    printf '[ERROR] 组件受管运行资源仍然存在: %s/%s\n' "${kinds[${uid}]}" "${names[${uid}]}" >&2
    exit 20
done
printf '[SUCCESS] 组件受管运行资源已移除，持久化数据按任务选择处理\n'
