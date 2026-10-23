#!/bin/bash

#===============================================================================
# 脚本名称：phase3.sh
# 功能：Kubemate phase3 组件脚本公共函数
# 作者：KubeFactory Team
# 版本：0.3.1
#===============================================================================

[ -n "${_KUBEFACTORY_PHASE3_LOADED:-}" ] && return 0
_KUBEFACTORY_PHASE3_LOADED=1

phase3_init() {
    set -o errexit -o nounset -o pipefail
    : "${KUBECONFIG:=/etc/kubernetes/admin.conf}"
    export KUBECONFIG
    mkdir -p -- "${KF_COMPONENT_RESOURCE_DIR}"
    : "${KF_COMPONENT_RESOURCE_DIR:?缺少任务组件资源目录}"
    if [ ! -d "${KF_COMPONENT_RESOURCE_DIR}" ]; then
        log_error "任务组件资源目录不存在: ${KF_COMPONENT_RESOURCE_DIR}"
        return 1
    fi
    if [ -n "${KF_COMPONENT_GROUP_KEY:-}" ] \
            && [[ ! "${KF_COMPONENT_GROUP_KEY}" =~ ^[a-z0-9][a-z0-9_-]*$ ]]; then
        log_error "组件组标识不安全: ${KF_COMPONENT_GROUP_KEY}"
        return 1
    fi
}

phase3_resource_path() {
    local relative_path="$1"
    local root candidate
    root=$(realpath -e "${KF_COMPONENT_RESOURCE_DIR}")
    candidate=$(realpath -m "${root}/${relative_path}")
    case "${candidate}" in
        "${root}"|"${root}"/*) printf '%s\n' "${candidate}" ;;
        *) log_error "资源路径越出任务目录: ${relative_path}"; return 1 ;;
    esac
}

phase3_helm_upgrade() {
    local release="$1"
    local namespace="$2"
    local chart="$3"
    shift 3
    local labels='app.kubernetes.io/managed-by=kubefactory'
    local -a atomic_args=()
    if [ -n "${KF_COMPONENT_GROUP_KEY:-}" ]; then
        labels+=",kubefactory.io/component-group=${KF_COMPONENT_GROUP_KEY}"
    fi
    if [[ "${KF_COMPONENT_MEDIA_SHA256:-}" =~ ^[0-9a-f]{64}$ ]]; then
        labels+=",kubefactory.io/media-sha256=${KF_COMPONENT_MEDIA_SHA256:0:63}"
    fi
    # Helm 会合并旧 release 标签。仅在确认受管身份且新介质摘要完整后迁移旧品牌标签，
    # 避免旧摘要随升级残留，也不能借迁移接管其他组件或外部 release。
    local metadata manager old_group new_group old_checksum
    if metadata=$(helm get metadata "${release}" --namespace "${namespace}" -o json 2>&1); then
        if printf '%s\n' "${metadata}" | grep -Eq '"kubefoundry\.io/(component-group|media-sha256)"'; then
            manager=$(printf '%s\n' "${metadata}" | sed -nE 's/.*"app.kubernetes.io\/managed-by"[[:space:]]*:[[:space:]]*"([^"]*)".*/\1/p')
            old_group=$(printf '%s\n' "${metadata}" | sed -nE 's/.*"kubefoundry\.io\/component-group"[[:space:]]*:[[:space:]]*"([^"]*)".*/\1/p')
            new_group=$(printf '%s\n' "${metadata}" | sed -nE 's/.*"kubefactory\.io\/component-group"[[:space:]]*:[[:space:]]*"([^"]*)".*/\1/p')
            old_checksum=$(printf '%s\n' "${metadata}" | sed -nE 's/.*"kubefoundry\.io\/media-sha256"[[:space:]]*:[[:space:]]*"([^"]*)".*/\1/p')
            [ -n "${KF_COMPONENT_GROUP_KEY:-}" ] && [[ "${KF_COMPONENT_MEDIA_SHA256:-}" =~ ^[0-9a-f]{64}$ ]] \
                && { { [ "${manager}" = kubefoundry ] && [ "${old_group}" = "${KF_COMPONENT_GROUP_KEY}" ]; } \
                    || { [ "${manager}" = kubefactory ] && [ "${new_group}" = "${KF_COMPONENT_GROUP_KEY}" ]; }; } \
                && { [ -z "${old_group}" ] || [ "${old_group}" = "${KF_COMPONENT_GROUP_KEY}" ]; } \
                && { [ -z "${new_group}" ] || [ "${new_group}" = "${KF_COMPONENT_GROUP_KEY}" ]; } \
                && { [ -z "${old_checksum}" ] || [[ "${old_checksum}" =~ ^[0-9a-f]{63}$ ]]; } || {
                log_error "旧 Helm release 归属或介质摘要证据不完整，拒绝迁移标签: ${namespace}/${release}"
                return 1
            }
            labels+=",kubefoundry.io/component-group=null,kubefoundry.io/media-sha256=null"
        fi
    elif [[ "${metadata}" != *'release: not found'* ]]; then
        log_error "无法核对 Helm release 元数据，拒绝升级: ${namespace}/${release}"
        return 1
    fi
    if [ "${KF_HELM_ATOMIC:-0}" = 1 ]; then
        case "$(helm version --short)" in
            v3.*) atomic_args+=(--atomic) ;;
            v4.*) atomic_args+=(--rollback-on-failure) ;;
            *) log_error "不支持的 Helm 主版本"; return 1 ;;
        esac
    fi
    helm upgrade --install "${release}" "${chart}" --namespace "${namespace}" \
        --create-namespace --wait --timeout "${KF_HELM_TIMEOUT:-10m}" \
        "${atomic_args[@]}" --labels "${labels}" "$@"
}

phase3_apply_managed() {
    local manifest="$1"
    local -a labels=(app.kubernetes.io/managed-by=kubefactory)
    if [ -n "${KF_COMPONENT_GROUP_KEY:-}" ]; then
        labels+=("kubefactory.io/component-group=${KF_COMPONENT_GROUP_KEY}")
    fi
    phase3_apply_crds_first "${manifest}"
    kubectl apply --server-side --field-manager=kubefactory --force-conflicts -f "${manifest}"
    kubectl label --overwrite -f "${manifest}" "${labels[@]}"
}

phase3_apply_crds_first() {
    local manifest="$1"
    local split_dir source document resources resource status
    local -a sources=()
    split_dir=$(mktemp -d)
    status=0

    if [ -d "${manifest}" ]; then
        while IFS= read -r -d '' source; do
            sources+=("${source}")
        done < <(find "${manifest}" -maxdepth 1 -type f \( -name '*.yaml' -o -name '*.yml' -o -name '*.json' \) -print0)
    else
        sources+=("${manifest}")
    fi

    if [ "${#sources[@]}" -gt 0 ]; then
        if ! awk -v output_dir="${split_dir}" '
            function flush_document() {
                if (document == "") return
                count++
                path = output_dir "/document-" count ".yaml"
                printf "%s", document > path
                close(path)
                document = ""
            }
            FNR == 1 && NR != 1 { flush_document() }
            /^---[[:space:]]*($|#)/ { flush_document(); next }
            { document = document $0 ORS }
            END { flush_document() }
        ' "${sources[@]}"; then
            status=1
        fi
    fi

    if [ "${status}" -eq 0 ]; then
        for document in "${split_dir}"/*.yaml; do
            [ -f "${document}" ] || continue
            if ! grep -Eq '^[[:space:]]*kind:[[:space:]]*CustomResourceDefinition([[:space:]]|$)' "${document}"; then
                continue
            fi
            if ! kubectl apply --server-side --field-manager=kubefactory --force-conflicts -f "${document}"; then
                status=1
                break
            fi
            if ! resources=$(kubectl get -f "${document}" -o name); then
                status=1
                break
            fi
            while IFS= read -r resource; do
                [ -z "${resource}" ] && continue
                if ! kubectl wait --for=condition=Established "${resource}" \
                        --timeout "${KF_CRD_TIMEOUT:-180s}"; then
                    status=1
                    break 2
                fi
            done <<< "${resources}"
        done
    fi

    rm -rf -- "${split_dir}"
    return "${status}"
}

phase3_ensure_namespace() {
    local namespace="$1"
    if kubectl get namespace "${namespace}" >/dev/null 2>&1; then
        log_info "命名空间已存在，跳过创建: ${namespace}"
    else
        kubectl create namespace "${namespace}"
    fi
}

phase3_apply_configmap() {
    local name="$1"
    local namespace="$2"
    local file="$3"
    local key="${4:-$(basename "${file}")}"
    local manifest
    [ -f "${file}" ] || { log_error "ConfigMap 源文件不存在: ${file}"; return 1; }
    [[ "${key}" =~ ^[-._A-Za-z0-9]+$ ]] || {
        log_error "ConfigMap 数据键不合法: ${key}"
        return 1
    }
    manifest=$(mktemp)
    {
        printf 'apiVersion: v1\nkind: ConfigMap\nmetadata:\n  name: %s\n  namespace: %s\n' \
            "${name}" "${namespace}"
        printf '  labels:\n    app.kubernetes.io/managed-by: kubefactory\ndata:\n  %s: |-\n' "${key}"
        sed 's/^/    /' "${file}"
    } > "${manifest}"
    if ! phase3_apply_managed "${manifest}"; then
        rm -f -- "${manifest}"
        return 1
    fi
    rm -f -- "${manifest}"
}

phase3_wait_rollout() {
    local kind="$1"
    local name="$2"
    local namespace="$3"
    kubectl rollout status "${kind}/${name}" --namespace "${namespace}" \
        --timeout "${KF_ROLLOUT_TIMEOUT:-10m}"
}

phase3_registry_image_exists() {
    local image="$1"
    local repository_and_reference repository reference
    repository_and_reference="${image#registry:5000/}"
    case "${repository_and_reference}" in
        *@sha256:*)
            repository="${repository_and_reference%@sha256:*}"
            reference="sha256:${repository_and_reference##*@sha256:}"
            [[ "${reference}" =~ ^sha256:[0-9a-f]{64}$ ]] || return 1
            ;;
        *:*)
            repository="${repository_and_reference%:*}"
            reference="${repository_and_reference##*:}"
            [ -n "${reference}" ] || return 1
            ;;
        *) return 1 ;;
    esac
    [ -n "${repository}" ] && [ "${repository}" != "${repository_and_reference}" ] || return 1
    curl --fail --silent --show-error --output /dev/null \
        --header 'Accept: application/vnd.docker.distribution.manifest.v2+json, application/vnd.docker.distribution.manifest.list.v2+json, application/vnd.oci.image.manifest.v1+json, application/vnd.oci.image.index.v1+json' \
        "http://registry:5000/v2/${repository}/manifests/${reference}"
}

phase3_redact() {
    sed -E 's/((password|token|secret|credential)[[:space:]]*[:=][[:space:]]*)[^[:space:]]+/\1[REDACTED]/Ig'
}

phase3_log_safe() {
    printf '%s\n' "$*" | phase3_redact | while IFS= read -r line; do
        log_info "${line}"
    done
}

export -f phase3_init phase3_resource_path phase3_helm_upgrade phase3_ensure_namespace \
    phase3_apply_configmap phase3_apply_crds_first phase3_apply_managed phase3_wait_rollout \
    phase3_registry_image_exists phase3_redact phase3_log_safe
