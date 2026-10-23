#!/bin/bash

#===============================================================================
# 脚本名称：uninstall-component.sh
# 功能：仅停止指定内置组件的受管运行资源，默认保留数据与恢复所需配置
# 作者：KubeFactory Team
# 版本：0.3.3
#===============================================================================

set -o errexit -o nounset -o pipefail
group="${1:?缺少组件组}"
data_mode="${2:-retain}"
case "${group}" in nfs|kubemate|traefik|storage_observability|prometheus|redis_sentinel) ;; *) log_error "未知组件组"; exit 64 ;; esac
case "${data_mode}" in retain|clear) ;; *) log_error "无效的数据处理方式"; exit 64 ;; esac
[ "${group}" = "${KF_COMPONENT_GROUP_KEY:-}" ] || { log_error "组件组与任务上下文不匹配"; exit 64; }
export KUBECONFIG="${KF_KUBECONFIG:-/etc/kubernetes/admin.conf}"
kubectl --request-timeout=30s get --raw=/readyz >/dev/null
kubectl --request-timeout=30s wait --for=condition=Ready nodes --all --timeout=60s >/dev/null
command -v helm >/dev/null 2>&1 || { log_error "缺少受管组件所需 Helm"; exit 64; }

# 清除本地目录需要额外的独占归属证据；不得将用户共享路径当成可删除目录。
if [ "${data_mode}" = clear ] && [[ "${group}" = nfs || "${group}" = prometheus ]]; then
    log_error "该组件使用共享目录或缺少独占归属记录的本地目录，拒绝清除；请使用保留数据卸载"
    exit 64
fi

umask 077
work_dir=$(mktemp -d)
trap 'rm -rf -- "${work_dir}"' EXIT
inventory="${work_dir}/inventory"
: > "${inventory}"
namespace=kubemate-system
[ "${group}" != redis_sentinel ] || namespace=redis-sentinel
declare -A releases=() owned=() present=() deployment_descendants=() kinds=() names=() spaces=() managers=() groups=() owners=() volumes=() instances=() tenants=() claims=() claim_uids=() policies=() provisioners=() paths=() hpa_targets=() job_states=()
case "${group}" in
    nfs) expected_releases=(nfs-subdir-external-provisioner) ;;
    storage_observability) expected_releases=(loki alloy) ;;
    redis_sentinel) expected_releases=(redis kubefactory-redis kubefoundry-redis) ;;
    *) expected_releases=() ;;
esac

# Helm release 的标签和资源上的 release 注解必须同时匹配；不执行 helm uninstall，
# 避免其 manifest 删除 PVC/Secret。release 元数据保留供 upgrade --install 重建。
list_args=(list --namespace "${namespace}" --short)
case "$(helm version --short)" in
    v3.*) list_args+=(--all) ;;
    v4.*) ;; # Helm 4 默认列出全部状态，不再接受 --all。
    *) log_error "不支持的 Helm 主版本，未执行删除"; exit 64 ;;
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
            printf '[ERROR] Helm release 不属于当前受管组件：新旧组件标签冲突\n' >&2
            exit 64
        fi
    done
    if [ "${metadata_owned}" != true ]; then
        log_error "Helm release 不属于当前受管组件，未执行删除: ${namespace}/${release}"
        exit 64
    fi
    releases["${release}"]=1
done

# 只读取元数据与卷引用，不收集 Secret 数据。清单含控制器生成的资源，用 UID 链确认归属。
# 兼容旧资源标签；新旧组件组冲突时输出冲突标记并拒绝接管。
template='{{range .items}}{{.kind}}|{{.metadata.namespace}}|{{.metadata.name}}|{{.metadata.uid}}|{{with .metadata.labels}}{{index . "app.kubernetes.io/managed-by"}}{{end}}|{{with .metadata.labels}}{{ $new := index . "kubefactory.io/component-group" }}{{ $old := index . "kubefoundry.io/component-group" }}{{if and $new $old (ne $new $old)}}__conflict__{{else if eq (index . "app.kubernetes.io/managed-by") "kubefoundry"}}{{$old}}{{else}}{{$new}}{{end}}{{end}}|{{with .metadata.annotations}}{{index . "meta.helm.sh/release-name"}}{{end}}|{{with .metadata.annotations}}{{index . "meta.helm.sh/release-namespace"}}{{end}}|{{range .metadata.ownerReferences}}{{.uid}},{{end}}|{{range .spec.volumes}}{{with .persistentVolumeClaim}}{{.claimName}},{{end}}{{end}}{{range .spec.template.spec.volumes}}{{with .persistentVolumeClaim}}{{.claimName}},{{end}}{{end}}{{range .spec.jobTemplate.spec.template.spec.volumes}}{{with .persistentVolumeClaim}}{{.claimName}},{{end}}{{end}}|{{with .metadata.labels}}{{index . "app.kubernetes.io/instance"}}{{end}}|{{with .metadata.labels}}{{index . "v1.min.io/tenant"}}{{end}}|{{.spec.volumeName}}|{{.spec.claimRef.namespace}}|{{.spec.claimRef.name}}|{{.spec.claimRef.uid}}|{{.spec.persistentVolumeReclaimPolicy}}|{{with .metadata.annotations}}{{index . "pv.kubernetes.io/provisioned-by"}}{{end}}|{{with .spec.hostPath}}{{.path}}{{end}}{{with .spec.local}}{{.path}}{{end}}{{range .spec.volumes}}{{with .hostPath}}{{.path}},{{end}}{{end}}{{range .spec.template.spec.volumes}}{{with .hostPath}}{{.path}},{{end}}{{end}}{{range .spec.jobTemplate.spec.template.spec.volumes}}{{with .hostPath}}{{.path}},{{end}}{{end}}|{{.spec.scaleTargetRef.kind}}|{{.spec.scaleTargetRef.name}}|{{range .status.conditions}}{{if and (eq .status "True") (or (eq .type "Complete") (eq .type "Failed"))}}terminal{{end}}{{end}}{{"\n"}}{{end}}'
resource_types='deployments.apps,statefulsets.apps,daemonsets.apps,replicasets.apps,replicationcontrollers,pods,jobs.batch,cronjobs.batch,services,endpoints,ingresses.networking.k8s.io,networkpolicies.networking.k8s.io,horizontalpodautoscalers.autoscaling,poddisruptionbudgets.policy,configmaps,secrets,persistentvolumeclaims,serviceaccounts,roles.rbac.authorization.k8s.io,rolebindings.rbac.authorization.k8s.io'
available=$(kubectl --request-timeout=30s api-resources --verbs=list --namespaced=true -o name)

# 删除控制器期间仍可能出现新 ReplicaSet/Pod。保留已审计 UID 链，每轮重新读取现存资源，
# 既发现这些子资源，也避免将仅同名、无相应归属的新资源算入目标。
load_inventory() {
    local custom kind ns name uid manager component release release_ns owner_uids pvc_names instance tenant
    local volume claim_ns claim_name claim_uid policy provisioner path hpa_kind hpa_name job_state changed owner
    local -a owner_list=()
    present=()
    kubectl --request-timeout=30s get "${resource_types}" --namespace "${namespace}" -o "go-template=${template}" > "${inventory}"
    for custom in tenants.minio.min.io prometheuses.monitoring.coreos.com alertmanagers.monitoring.coreos.com; do
        if printf '%s\n' "${available}" | grep -Fx "${custom}" >/dev/null; then
            kubectl --request-timeout=30s get "${custom}" --namespace "${namespace}" -o "go-template=${template}" >> "${inventory}"
        fi
    done
    kubectl --request-timeout=30s get persistentvolumes -o "go-template=${template}" >> "${inventory}"
    while IFS='|' read -r kind ns name uid manager component release release_ns owner_uids pvc_names instance tenant volume claim_ns claim_name claim_uid policy provisioner path hpa_kind hpa_name job_state; do
        [ -n "${uid}" ] || continue
        [[ "${uid}" =~ ^[A-Za-z0-9][A-Za-z0-9-]*$ ]] || { log_error "资源清单包含无效 UID，已停止卸载"; exit 64; }
        present["${uid}"]=1
        kinds["${uid}"]="${kind}"; names["${uid}"]="${name}"; spaces["${uid}"]="${ns}"
        managers["${uid}"]="${manager}"; groups["${uid}"]="${component}"; owners["${uid}"]="${owner_uids}"
        volumes["${uid}"]="${pvc_names}"; instances["${uid}"]="${instance}"; tenants["${uid}"]="${tenant}"
        claims["${uid}"]="${volume}|${claim_ns}|${claim_name}"; claim_uids["${uid}"]="${claim_uid}"
        policies["${uid}"]="${policy}"; provisioners["${uid}"]="${provisioner}"; paths["${uid}"]="${path}"
        hpa_targets["${uid}"]="${hpa_kind}|${hpa_name}"
        job_states["${uid}"]="${job_state}"
        if { { [ "${manager}" = kubefactory ] || [ "${manager}" = kubefoundry ]; } && [ "${component}" = "${group}" ]; } \
                || { [ -n "${release}" ] && [ "${release_ns}" = "${namespace}" ] && [ -n "${releases[${release}]:-}" ]; }; then
            if [ -n "${component}" ] && [ "${component}" != '<no value>' ] && [ "${component}" != "${group}" ]; then
                log_error "发现 Helm 资源与组件标签冲突，未执行删除: ${kind}/${name}"; exit 64
            fi
            owned["${uid}"]=1
        fi
        [ "${kind}" != Deployment ] || [ -z "${owned[${uid}]:-}" ] || deployment_descendants["${uid}"]=1
    done < "${inventory}"

    # 固定点遍历覆盖 Deployment→ReplicaSet→Pod、Operator CR→StatefulSet→Pod。
    changed=1
    while [ "${changed}" -eq 1 ]; do
        changed=0
        for uid in "${!kinds[@]}"; do
            IFS=',' read -r -a owner_list <<< "${owners[${uid}]}"
            for owner in "${owner_list[@]}"; do
                [ -n "${owner}" ] && [ -n "${owned[${owner}]:-}" ] || continue
                if [[ -n "${groups[${uid}]}" && "${groups[${uid}]}" != '<no value>' && "${groups[${uid}]}" != "${group}" ]]; then
                    log_error "发现跨组件 owner 引用，未执行删除: ${kinds[${uid}]}/${names[${uid}]}"; exit 64
                fi
                if [ -z "${owned[${uid}]:-}" ]; then owned["${uid}"]=1; changed=1; fi
                if [ -n "${deployment_descendants[${owner}]:-}" ] && [ -z "${deployment_descendants[${uid}]:-}" ]; then
                    deployment_descendants["${uid}"]=1; changed=1
                fi
            done
        done
    done
}
load_inventory

# 内置组件没有定时任务。存在额外调度器或未结束 Job 时，不能证明 orphan 后不会补建 Pod。
for uid in "${!owned[@]}"; do
    if [ "${kinds[${uid}]}" = CronJob ] \
            || { [ "${kinds[${uid}]}" = Job ] && [ "${job_states[${uid}]}" != terminal ]; }; then
        log_error "存在定时任务或未结束的 Job，请先停止该调度器后再卸载组件: ${kinds[${uid}]}/${names[${uid}]}"
        exit 64
    fi
done

# 保留 Operator CR 时，必须能停止对应的本组 Operator；外部 HPA 不能继续将其拉起。
operator_name=
case "${group}" in storage_observability) operator_name=minio-operator ;; prometheus) operator_name=prometheus-operator ;; esac
if [ -n "${operator_name}" ]; then
    operator_uid=
    for uid in "${!owned[@]}"; do
        if [ "${kinds[${uid}]}" = Deployment ] && [ "${names[${uid}]}" = "${operator_name}" ]; then operator_uid="${uid}"; fi
    done
    for uid in "${!owned[@]}"; do
        case "${kinds[${uid}]}" in Tenant|Prometheus|Alertmanager)
            [ -n "${operator_uid}" ] || { log_error "保留 CR 但无法确认受管 Operator，未执行删除"; exit 64; } ;;
        esac
    done
fi
for uid in "${!kinds[@]}"; do
    [ "${kinds[${uid}]}" = HorizontalPodAutoscaler ] || continue
    IFS='|' read -r hpa_kind hpa_name <<< "${hpa_targets[${uid}]}"
    [ "${hpa_kind}" = Deployment ] || continue
    for target in "${!owned[@]}"; do
        if [ "${kinds[${target}]}" = Deployment ] && [ "${names[${target}]}" = "${hpa_name}" ]; then
            log_error "HPA 仍会调整组件 Deployment，未执行删除；请先单独停用 HPA: ${names[${uid}]}"; exit 64
        fi
    done
done

# PVC 的清除只接受明确受管标签或受管 Redis/MinIO 工作负载的精确名称与标签。
# 所有审计在第一个 delete/patch 之前完成，归属不明、跨组引用或 Retain 卷一律失败。
declare -A clear_pvcs=() clear_pvs=()
if [ "${data_mode}" = clear ]; then
    for uid in "${!owned[@]}"; do
        if [ "${kinds[${uid}]}" != PersistentVolume ] && [ -n "${paths[${uid}]}" ]; then
            log_error "组件引用宿主目录但缺少可证明独占的清除记录，未执行删除: ${kinds[${uid}]}/${names[${uid}]}"; exit 64
        fi
    done
    for uid in "${!kinds[@]}"; do
        [ "${kinds[${uid}]}" = PersistentVolumeClaim ] || continue
        candidate="${owned[${uid}]:-}"
        if [ "${group}" = redis_sentinel ] && [ -n "${releases[redis]:-}" ] \
                && [ "${instances[${uid}]}" = redis ] && [[ "${names[${uid}]}" =~ ^redis-data-redis-node-[0-2]$ ]]; then candidate=1; fi
        if [ "${group}" = storage_observability ] && [ "${tenants[${uid}]}" = kubemate-minio ]; then
            for parent in "${!owned[@]}"; do
                if [ "${kinds[${parent}]}" = Tenant ] && [ "${names[${parent}]}" = kubemate-minio ]; then candidate=1; fi
            done
        fi
        selected_reference=0
        for consumer in "${!owned[@]}"; do
            case ",${volumes[${consumer}]}" in *",${names[${uid}]},"*) selected_reference=1 ;; esac
        done
        [ -n "${candidate}" ] || [ "${selected_reference}" -eq 1 ] || continue
        for consumer in "${!kinds[@]}"; do
            case ",${volumes[${consumer}]}" in *",${names[${uid}]},"*)
                if [ -z "${candidate}" ] || [ -z "${owned[${consumer}]:-}" ]; then
                    log_error "PVC 归属不明或被其他工作负载引用，未执行删除: ${names[${uid}]}"; exit 64
                fi ;;
            esac
        done
        [ -n "${candidate}" ] || continue
        clear_pvcs["${uid}"]=1
        IFS='|' read -r volume _ _ <<< "${claims[${uid}]}"
        [ -n "${volume}" ] && [ "${volume}" != '<no value>' ] || continue
        found=0
        for pv in "${!kinds[@]}"; do
            [ "${kinds[${pv}]}" = PersistentVolume ] && [ "${names[${pv}]}" = "${volume}" ] || continue
            IFS='|' read -r _ claim_ns claim_name <<< "${claims[${pv}]}"
            if [ "${claim_ns}" != "${namespace}" ] || [ "${claim_name}" != "${names[${uid}]}" ] \
                    || [ "${claim_uids[${pv}]}" != "${uid}" ] || [ "${policies[${pv}]}" != Delete ] \
                    || [[ -z "${provisioners[${pv}]}" || "${provisioners[${pv}]}" = '<no value>' ]]; then
                log_error "PV 缺少独占声明或自动清除能力，未执行删除: ${volume}"; exit 64
            fi
            clear_pvs["${pv}"]=1; found=1
        done
        [ "${found}" -eq 1 ] || { log_error "PVC 绑定的 PV 不在审计清单，未执行删除: ${volume}"; exit 64; }
    done
fi

# 完整审计之后先停止本组 Deployment（含 Operator），等待其 Pod 终止。
# 仅 rollout status 不能证明缩容后的终止中 Pod 已退出，需继续逐个等待删除。
for uid in "${!owned[@]}"; do
    [ "${kinds[${uid}]}" = Deployment ] || continue
    # UID test 与缩容在同一 PATCH 原子执行，不能缩容审计后出现的同名 Deployment。
    if ! kubectl --request-timeout=30s patch Deployment "${names[${uid}]}" --namespace "${namespace}" --type=json \
            -p '[{"op":"test","path":"/metadata/uid","value":"'"${uid}"'"},{"op":"add","path":"/spec/replicas","value":0}]'; then
        log_error "组件 Deployment UID 条件缩容失败，已停止卸载: ${names[${uid}]}"; exit 1
    fi
    kubectl --request-timeout=30s rollout status "deployment/${names[${uid}]}" --namespace "${namespace}" --timeout=120s
done
load_inventory
for uid in "${!present[@]}"; do
    if [ "${kinds[${uid}]}" = Pod ] && [ -n "${deployment_descendants[${uid}]:-}" ]; then
        kubectl --request-timeout=30s wait --for=delete "pod/${names[${uid}]}" --namespace "${namespace}" --timeout=120s
    fi
done

# orphan 会移除 ownerReferences。先给模板和当前运行资源补齐受管标签，保证退出窗口
# 新建的 Pod 以及重试时已成为孤儿的 Pod 仍能被准确识别。只修改已通过 UID 审计的目标。
for uid in "${!present[@]}"; do
    [ -n "${owned[${uid}]:-}" ] || continue
    case "${kinds[${uid}]}" in StatefulSet|DaemonSet)
        # merge patch 保留其他模板标签；服务端 UID 不可变校验拒绝修改同名替代对象。
        if ! kubectl --request-timeout=30s patch "${kinds[${uid}]}" "${names[${uid}]}" --namespace "${namespace}" --type=merge \
                -p '{"metadata":{"uid":"'"${uid}"'"},"spec":{"template":{"metadata":{"labels":{"app.kubernetes.io/managed-by":"kubefactory","kubefactory.io/component-group":"'"${group}"'"}}}}}'; then
            log_error "工作负载模板 UID 条件更新失败，已停止卸载: ${kinds[${uid}]}/${names[${uid}]}"; exit 1
        fi
        generation=$(kubectl --request-timeout=30s get "${kinds[${uid}]}" "${names[${uid}]}" --namespace "${namespace}" -o jsonpath='{.metadata.generation}')
        [[ "${generation}" =~ ^[1-9][0-9]*$ ]] || { log_error "工作负载 generation 无效，已停止卸载"; exit 64; }
        kubectl --request-timeout=30s wait "--for=jsonpath={.status.observedGeneration}=${generation}" \
            "${kinds[${uid}]}/${names[${uid}]}" --namespace "${namespace}" --timeout=120s ;;
    esac
done
load_inventory
runtime_kinds=(Deployment DaemonSet StatefulSet CronJob Job ReplicaSet ReplicationController Pod Service Endpoints Ingress NetworkPolicy HorizontalPodAutoscaler PodDisruptionBudget)
for kind in "${runtime_kinds[@]}"; do
    for uid in "${!present[@]}"; do
        [ -n "${owned[${uid}]:-}" ] && [ "${kinds[${uid}]}" = "${kind}" ] || continue
        # 控制器可能在清单读取后替换 Pod。先核对 UID，并以 resourceVersion 防止改动同名新资源。
        identity=$(kubectl --request-timeout=30s get "${kind}" "${names[${uid}]}" --namespace "${namespace}" \
            --ignore-not-found -o 'jsonpath={.metadata.uid}{"|"}{.metadata.resourceVersion}')
        [ -n "${identity}" ] || continue
        IFS='|' read -r current_uid resource_version <<< "${identity}"
        [ "${current_uid}" = "${uid}" ] && [ -n "${resource_version}" ] || {
            log_error "运行资源身份已变化，已停止卸载: ${kind}/${names[${uid}]}"; exit 64;
        }
        if ! kubectl --request-timeout=30s label "${kind}" "${names[${uid}]}" --namespace "${namespace}" --overwrite \
                --resource-version="${resource_version}" app.kubernetes.io/managed-by=kubefactory \
                "kubefactory.io/component-group=${group}" > "${work_dir}/label-result" 2>&1; then
            current_uid=$(kubectl --request-timeout=30s get "${kind}" "${names[${uid}]}" --namespace "${namespace}" \
                --ignore-not-found -o jsonpath='{.metadata.uid}')
            # 只忽略已确认消失的对象；权限、网络和版本冲突仍须报错停止。
            [ -n "${current_uid}" ] || continue
            cat "${work_dir}/label-result" >&2
            log_error "运行资源标签更新失败，已停止卸载: ${kind}/${names[${uid}]}"; exit 1
        fi
        cat "${work_dir}/label-result"
    done
done

# kubectl 1.30 的 --raw 配合 -f 会发送 DELETE 正文；普通按名称 delete 不携带 UID 前置条件。
# 将最终删除和等待绑定清单中的 UID，防止审计后出现的同名资源被误删。
delete_owned_resource() {
    local kind="$1" name="$2" ns="$3" expected_uid="$4" api resource url current_uid deadline
    [[ "${name}" =~ ^[a-z0-9]([-a-z0-9.]*[a-z0-9])?$ ]] \
        && [[ "${ns}" =~ ^[a-z0-9]([-a-z0-9]*[a-z0-9])?$ ]] \
        && [[ "${expected_uid}" =~ ^[A-Za-z0-9][A-Za-z0-9-]*$ ]] \
        || { log_error "删除目标名称、命名空间或审计 UID 无效，已停止卸载"; return 64; }
    case "${kind}" in
        Deployment) api=/apis/apps/v1; resource=deployments ;;
        DaemonSet) api=/apis/apps/v1; resource=daemonsets ;;
        StatefulSet) api=/apis/apps/v1; resource=statefulsets ;;
        ReplicaSet) api=/apis/apps/v1; resource=replicasets ;;
        CronJob) api=/apis/batch/v1; resource=cronjobs ;;
        Job) api=/apis/batch/v1; resource=jobs ;;
        Ingress) api=/apis/networking.k8s.io/v1; resource=ingresses ;;
        NetworkPolicy) api=/apis/networking.k8s.io/v1; resource=networkpolicies ;;
        HorizontalPodAutoscaler) api=/apis/autoscaling/v2; resource=horizontalpodautoscalers ;;
        PodDisruptionBudget) api=/apis/policy/v1; resource=poddisruptionbudgets ;;
        ReplicationController) api=/api/v1; resource=replicationcontrollers ;;
        Pod) api=/api/v1; resource=pods ;;
        Service) api=/api/v1; resource=services ;;
        Endpoints) api=/api/v1; resource=endpoints ;;
        PersistentVolumeClaim) api=/api/v1; resource=persistentvolumeclaims ;;
        *) log_error "没有经过审核的资源删除接口: ${kind}"; return 64 ;;
    esac
    url="${api}/namespaces/${ns}/${resource}/${name}"
    printf '{"apiVersion":"v1","kind":"DeleteOptions","preconditions":{"uid":"%s"},"propagationPolicy":"Orphan"}\n' \
        "${expected_uid}" > "${work_dir}/delete-options.json"
    if ! kubectl --request-timeout=30s delete --raw="${url}" -f "${work_dir}/delete-options.json" \
            > "${work_dir}/delete-result" 2>&1; then
        # raw 分支不实现 --ignore-not-found。仅 API 明确 NotFound 且复查仍不存在时允许继续。
        # UID 冲突、鉴权或网络失败都必须停止，不能因稍后对象又消失而掩盖错误。
        if grep -F 'Error from server (NotFound):' "${work_dir}/delete-result" >/dev/null; then
            current_uid=$(kubectl --request-timeout=30s get "${kind}" "${name}" --namespace "${ns}" \
                --ignore-not-found -o jsonpath='{.metadata.uid}')
            [ -n "${current_uid}" ] || return 0
        fi
        cat "${work_dir}/delete-result" >&2
        log_error "受管资源 UID 条件删除失败，已停止后续清除: ${kind}/${name}"
        return 1
    fi
    # raw 仅提交请求，不等待终止；仍须等原对象完全消失后才能处理后续工作负载和 PVC。
    deadline=$((SECONDS + 120))
    while true; do
        current_uid=$(kubectl --request-timeout=30s get "${kind}" "${name}" --namespace "${ns}" \
            --ignore-not-found -o jsonpath='{.metadata.uid}')
        [ -n "${current_uid}" ] || break
        [ "${current_uid}" = "${expected_uid}" ] || {
            log_error "删除等待期间资源身份已变化，已停止后续清除: ${kind}/${name}"; return 64;
        }
        [ "${SECONDS}" -lt "${deadline}" ] || {
            log_error "等待受管资源删除超时，已停止后续清除: ${kind}/${name}"; return 1;
        }
        sleep 1
    done
    log_info "已删除受管资源: ${kind}/${name}"
    return 0
}

# orphan 保留凭据、PVC 和 CR 配置。每轮再次发现控制器退出期间产生的子资源。
# 不删除 Namespace、CRD、OpenEBS、StorageClass、Secret、ConfigMap 或宿主目录。
for ((round = 0; round < 4; round++)); do
    load_inventory
    found=0
    for kind in "${runtime_kinds[@]}"; do
        for uid in "${!present[@]}"; do
            [ -n "${owned[${uid}]:-}" ] && [ "${kinds[${uid}]}" = "${kind}" ] || continue
            found=1
            [ "${round}" -lt 3 ] || { log_error "组件运行资源仍被重建，已停止后续清除"; exit 64; }
            delete_owned_resource "${kind}" "${names[${uid}]}" "${spaces[${uid}]}" "${uid}"
        done
    done
    [ "${found}" -ne 0 ] || break
done
if [ "${data_mode}" = clear ]; then
    for uid in "${!clear_pvcs[@]}"; do
        [ -n "${present[${uid}]:-}" ] || continue
        # 清理运行资源期间出现的新共享引用，也必须阻止删除数据。
        for consumer in "${!present[@]}"; do
            case ",${volumes[${consumer}]}" in *",${names[${uid}]},"*)
                if [ -z "${owned[${consumer}]:-}" ]; then
                    log_error "PVC 新增了其他工作负载引用，已停止数据清除: ${names[${uid}]}"; exit 64
                fi ;;
            esac
        done
    done
    for uid in "${!clear_pvcs[@]}"; do
        [ -n "${present[${uid}]:-}" ] || continue
        delete_owned_resource PersistentVolumeClaim "${names[${uid}]}" "${namespace}" "${uid}"
    done
    for pv in "${!clear_pvs[@]}"; do
        kubectl --request-timeout=30s wait --for=delete "pv/${names[${pv}]}" --timeout=120s
    done
    log_success "组件运行资源已卸载，独占动态数据卷已由 provisioner 清除；凭据、配置和 Helm 记录保留"
else
    log_success "组件运行资源已卸载；PVC/PV、凭据、配置、Helm 记录和宿主目录均已保留"
fi
