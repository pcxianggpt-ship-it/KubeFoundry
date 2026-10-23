#!/bin/bash
set -o errexit -o nounset -o pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
TMP=$(mktemp -d)
trap 'rm -rf -- "${TMP}"' EXIT
mkdir -p "${TMP}/bin"
export PATH="${TMP}/bin:${PATH}" KF_LIFECYCLE_TRACE="${TMP}/trace" KF_LIFECYCLE_INVENTORY="${TMP}/inventory" KF_LIFECYCLE_PVS="${TMP}/pvs"
export KF_COMPONENT_GROUP_KEY=redis_sentinel KF_KUBECONFIG="${TMP}/admin.conf"
export KF_LIFECYCLE_GROUP=redis_sentinel
log_info() { printf '%s\n' "$*"; }
log_success() { printf '%s\n' "$*"; }
log_error() { printf '%s\n' "$*" >&2; }
export -f log_info log_success log_error

cat > "${TMP}/bin/helm" <<'EOF'
#!/bin/bash
printf 'helm %s\n' "$*" >> "${KF_LIFECYCLE_TRACE}"
case "$*" in
    'version --short') printf 'v%s.0.0\n' "${KF_LIFECYCLE_HELM_MAJOR:-3}" ;;
    'list '*) printf '%s\n' "${KF_LIFECYCLE_RELEASE:-redis}" ;;
    'get metadata '*) printf '{"labels":{"app.kubernetes.io/managed-by":"%s","%s.io/component-group":"%s"}}\n' \
        "${KF_LIFECYCLE_BRAND:-kubefactory}" "${KF_LIFECYCLE_BRAND:-kubefactory}" "${KF_LIFECYCLE_GROUP}" ;;
    *) exit 99 ;;
esac
EOF
cat > "${TMP}/bin/kubectl" <<'EOF'
#!/bin/bash
# Go template 文本含任意资源名；只解析真实命令和首个资源参数。
printf 'kubectl %s\n' "${*:1:5}" >> "${KF_LIFECYCLE_TRACE}"
[ "${1#--request-timeout=}" = "${1}" ] || shift
case "${1:-} ${2:-}" in
    'get --raw=/readyz') exit "${KF_LIFECYCLE_API_EXIT:-0}" ;;
    'wait --for=condition=Ready') exit 0 ;;
    'api-resources '*) exit 0 ;;
    'get persistentvolumes') cat "${KF_LIFECYCLE_PVS}" ;;
    'get deployments.apps,'*)
        [ "${KF_LIFECYCLE_LIST_EXIT:-0}" -eq 0 ] || exit "${KF_LIFECYCLE_LIST_EXIT}"
        if [[ "$*" = *'.metadata.namespace'* ]]; then cat "${KF_LIFECYCLE_INVENTORY}"
        else awk -F'|' 'BEGIN {OFS="|"} $1 != "Secret" && $1 != "ConfigMap" && $1 != "PersistentVolumeClaim" {print $1,$3,$4,$5,$6,$7,$8,$9}' "${KF_LIFECYCLE_INVENTORY}"
        fi ;;
    'scale deployment') printf '禁止无UID条件的按名称缩容\n' >&2; exit 92 ;;
    'rollout status') exit 0 ;;
    'patch '*)
        kind=$2; name=$3; patch=${!#}
        if [ "${kind}" = Deployment ]; then
            [[ "$*" = *'--type=json'* ]] \
                && [[ "${patch}" = '[{"op":"test","path":"/metadata/uid","value":'* ]] \
                && [[ "${patch}" = *'{"op":"add","path":"/spec/replicas","value":0}]' ]] || exit 91
            expected_uid=$(printf '%s\n' "${patch}" | sed -n 's/.*"path":"\/metadata\/uid","value":"\([A-Za-z0-9-]*\)".*/\1/p')
            [ "${KF_LIFECYCLE_SCALE_EXIT:-0}" -eq 0 ] || exit "${KF_LIFECYCLE_SCALE_EXIT}"
        else
            [[ "$*" = *'--type=merge'* ]] && [[ "${patch}" = '{"metadata":{"uid":'* ]] \
                && [[ "${patch}" = *'"spec":{"template":{"metadata":{"labels":{"app.kubernetes.io/managed-by":"kubefactory","kubefactory.io/component-group":'* ]] || exit 90
            expected_uid=$(printf '%s\n' "${patch}" | sed -n 's/.*"metadata":{"uid":"\([A-Za-z0-9-]*\)"}.*/\1/p')
        fi
        [ -n "${expected_uid}" ] || exit 89
        printf 'kubectl-patch-uid %s %s %s\n' "${kind}" "${name}" "${expected_uid}" >> "${KF_LIFECYCLE_TRACE}"
        if [ "${KF_LIFECYCLE_REPLACE_ON_PATCH:-}" = "${kind}" ]; then
            awk -F'|' -v kind="${kind}" -v name="${name}" 'BEGIN {OFS="|"} $1 == kind && $3 == name {$4="foreign-patch-replacement-uid"; $5="foreign-manager"; $6="foreign-group"} {print}' \
                "${KF_LIFECYCLE_INVENTORY}" > "${KF_LIFECYCLE_INVENTORY}.next"
            mv "${KF_LIFECYCLE_INVENTORY}.next" "${KF_LIFECYCLE_INVENTORY}"
        fi
        current_uid=$(awk -F'|' -v kind="${kind}" -v name="${name}" '$1 == kind && $3 == name {print $4}' "${KF_LIFECYCLE_INVENTORY}")
        if [ "${current_uid}" != "${expected_uid}" ]; then
            printf 'Error from server (Invalid): UID test or immutable metadata.uid validation failed\n' >&2
            exit 1
        fi
        [ "${KF_LIFECYCLE_PATCH_EXIT:-0}" -eq 0 ] || exit "${KF_LIFECYCLE_PATCH_EXIT}"
        printf 'kubectl-patch-applied %s %s\n' "${kind}" "${name}" >> "${KF_LIFECYCLE_TRACE}"
        exit 0 ;;
    'label '*)
        printf 'kubectl-label %s\n' "$*" >> "${KF_LIFECYCLE_TRACE}"
        if [ "${KF_LIFECYCLE_GONE_ON_LABEL:-0}" = 1 ] && [ "$2" = Pod ]; then
            awk -F'|' -v name="$3" '!($1 == "Pod" && $3 == name)' "${KF_LIFECYCLE_INVENTORY}" > "${KF_LIFECYCLE_INVENTORY}.next"
            mv "${KF_LIFECYCLE_INVENTORY}.next" "${KF_LIFECYCLE_INVENTORY}"
            printf 'Error from server (NotFound)\n' >&2
            exit 1
        fi
        exit "${KF_LIFECYCLE_LABEL_EXIT:-0}" ;;
    'get StatefulSet'|'get DaemonSet'|'get Deployment'|'get ReplicaSet'|'get Pod'|'get Service'|'get Endpoints'|'get PersistentVolumeClaim')
        if [[ "$*" = *'.metadata.uid'* ]]; then
            [ "${KF_LIFECYCLE_IDENTITY_EXIT:-0}" -eq 0 ] || exit "${KF_LIFECYCLE_IDENTITY_EXIT}"
            if [ "${KF_LIFECYCLE_GONE_ON_GET:-0}" = 1 ] && [ "$2" = Pod ]; then exit 0; fi
            awk -F'|' -v kind="$2" -v name="$3" -v replaced="${KF_LIFECYCLE_REPLACED_UID:-0}" -v args="$*" \
                '$1 == kind && $3 == name {printf "%s", replaced == 1 ? "replacement-uid" : $4; if (args ~ /resourceVersion/) printf "|7"}' "${KF_LIFECYCLE_INVENTORY}"
        else printf '2\n'; fi ;;
    'wait --for=jsonpath='*) exit "${KF_LIFECYCLE_OBSERVED_EXIT:-0}" ;;
    'delete '*)
        # 模拟 apiserver 对 raw DELETE 正文的 UID 前置条件校验，不能退化为按名称删除。
        [[ "$2" = --raw=* ]] || { printf '缺少 raw UID 条件删除\n' >&2; exit 97; }
        url=${2#--raw=}
        resource=${url%/*}; resource=${resource##*/}
        name=${url##*/}
        case "${resource}" in
            deployments) kind=Deployment; api=/apis/apps/v1 ;;
            daemonsets) kind=DaemonSet; api=/apis/apps/v1 ;;
            statefulsets) kind=StatefulSet; api=/apis/apps/v1 ;;
            replicasets) kind=ReplicaSet; api=/apis/apps/v1 ;;
            cronjobs) kind=CronJob; api=/apis/batch/v1 ;;
            jobs) kind=Job; api=/apis/batch/v1 ;;
            ingresses) kind=Ingress; api=/apis/networking.k8s.io/v1 ;;
            networkpolicies) kind=NetworkPolicy; api=/apis/networking.k8s.io/v1 ;;
            horizontalpodautoscalers) kind=HorizontalPodAutoscaler; api=/apis/autoscaling/v2 ;;
            poddisruptionbudgets) kind=PodDisruptionBudget; api=/apis/policy/v1 ;;
            replicationcontrollers) kind=ReplicationController; api=/api/v1 ;;
            pods) kind=Pod; api=/api/v1 ;;
            services) kind=Service; api=/api/v1 ;;
            endpoints) kind=Endpoints; api=/api/v1 ;;
            persistentvolumeclaims) kind=PersistentVolumeClaim; api=/api/v1 ;;
            *) exit 96 ;;
        esac
        [ "${url}" = "${api}/namespaces/${KF_LIFECYCLE_NAMESPACE:-redis-sentinel}/${resource}/${name}" ] || exit 95
        [ "$3" = -f ] || exit 94
        options=$(cat "$4")
        expected_uid=$(printf '%s\n' "${options}" | sed -n 's/.*"preconditions":{"uid":"\([A-Za-z0-9-]*\)"}.*/\1/p')
        [ -n "${expected_uid}" ] && [[ "${options}" = *'"kind":"DeleteOptions"'* ]] \
            && [[ "${options}" = *'"apiVersion":"v1"'* ]] \
            && [[ "${options}" = *'"propagationPolicy":"Orphan"'* ]] || exit 93
        printf 'kubectl-delete-uid %s %s %s\n' "${kind}" "${name}" "${expected_uid}" >> "${KF_LIFECYCLE_TRACE}"
        if [ "${KF_LIFECYCLE_REPLACE_ON_DELETE:-}" = "${kind}" ]; then
            awk -F'|' -v kind="${kind}" -v name="${name}" 'BEGIN {OFS="|"} $1 == kind && $3 == name {$4="foreign-replacement-uid"; $5="foreign-manager"; $6="foreign-group"} {print}' \
                "${KF_LIFECYCLE_INVENTORY}" > "${KF_LIFECYCLE_INVENTORY}.next"
            mv "${KF_LIFECYCLE_INVENTORY}.next" "${KF_LIFECYCLE_INVENTORY}"
        fi
        if [ "${KF_LIFECYCLE_GONE_ON_DELETE:-}" = "${kind}" ]; then
            awk -F'|' -v kind="${kind}" -v name="${name}" '!($1 == kind && $3 == name)' \
                "${KF_LIFECYCLE_INVENTORY}" > "${KF_LIFECYCLE_INVENTORY}.next"
            mv "${KF_LIFECYCLE_INVENTORY}.next" "${KF_LIFECYCLE_INVENTORY}"
        fi
        if [ "${KF_LIFECYCLE_CONFLICT_THEN_GONE:-}" = "${kind}" ]; then
            awk -F'|' -v kind="${kind}" -v name="${name}" '!($1 == kind && $3 == name)' \
                "${KF_LIFECYCLE_INVENTORY}" > "${KF_LIFECYCLE_INVENTORY}.next"
            mv "${KF_LIFECYCLE_INVENTORY}.next" "${KF_LIFECYCLE_INVENTORY}"
            printf 'Error from server (Conflict): UID precondition failed\n' >&2
            exit 1
        fi
        current_uid=$(awk -F'|' -v kind="${kind}" -v name="${name}" '$1 == kind && $3 == name {print $4}' "${KF_LIFECYCLE_INVENTORY}")
        if [ -z "${current_uid}" ]; then printf 'Error from server (NotFound): resource not found\n' >&2; exit 1; fi
        if [ "${current_uid}" != "${expected_uid}" ]; then printf 'Error from server (Conflict): UID precondition failed\n' >&2; exit 1; fi
        # 原回归保留可读操作轨迹；以下删除只会作用于已匹配的 UID。
        [ "${kind}" != PersistentVolumeClaim ] || kind=pvc
        set -- delete "${kind}" "${name}"
        printf 'kubectl delete %s %s\n' "$2" "$3" >> "${KF_LIFECYCLE_TRACE}"
        [ "${KF_LIFECYCLE_DELETE_EXIT:-0}" -eq 0 ] || exit "${KF_LIFECYCLE_DELETE_EXIT}"
        awk -F'|' -v kind="$2" -v name="$3" '!(($1 == kind || (kind == "pvc" && $1 == "PersistentVolumeClaim")) && $3 == name)' \
            "${KF_LIFECYCLE_INVENTORY}" > "${KF_LIFECYCLE_INVENTORY}.next"
        mv "${KF_LIFECYCLE_INVENTORY}.next" "${KF_LIFECYCLE_INVENTORY}"
        # 模拟控制器被删除前最后创建的 Pod，下一轮必须重新发现并删除。
        if [ "$2 $3" = 'StatefulSet redis-node' ] && [ "${KF_LIFECYCLE_SPAWN_POD:-0}" = 1 ]; then
            printf 'Pod|redis-sentinel|redis-node-late|pod-late|||||sts-1,||||||||||\n' >> "${KF_LIFECYCLE_INVENTORY}"
        fi
        if [ "${KF_LIFECYCLE_REPLACE_AFTER_DELETE:-}" = "$2" ]; then
            printf '%s|redis-sentinel|%s|foreign-after-delete-uid|foreign-manager|foreign-group||||||||||||||||\n' "$2" "$3" >> "${KF_LIFECYCLE_INVENTORY}"
        fi ;;
    'wait --for=delete')
        [ "${KF_LIFECYCLE_WAIT_EXIT:-0}" -eq 0 ] || exit "${KF_LIFECYCLE_WAIT_EXIT}"
        if [[ "$3" = pod/* ]]; then
            awk -F'|' -v name="${3#pod/}" '!($1 == "Pod" && $3 == name)' "${KF_LIFECYCLE_INVENTORY}" > "${KF_LIFECYCLE_INVENTORY}.next"
            mv "${KF_LIFECYCLE_INVENTORY}.next" "${KF_LIFECYCLE_INVENTORY}"
        fi ;;
    *) exit 98 ;;
esac
EOF
chmod +x "${TMP}/bin/helm" "${TMP}/bin/kubectl"

# 22 列是实际 kubectl Go template 的输出字段。仅省略的数据列保持为空。
fixture() {
    : > "${KF_LIFECYCLE_TRACE}"
    cat > "${KF_LIFECYCLE_INVENTORY}" <<'EOF'
StatefulSet|redis-sentinel|redis-node|sts-1|Helm||redis|redis-sentinel|||||||||||
Pod|redis-sentinel|redis-node-0|pod-1|||||sts-1,|redis-data-redis-node-0,|||||||||
Secret|redis-sentinel|redis-auth|secret-1|kubefactory|redis_sentinel|||||||||||||
ConfigMap|redis-sentinel|redis-config|config-1|Helm||redis|redis-sentinel|||||||||||
PersistentVolumeClaim|redis-sentinel|redis-data-redis-node-0|pvc-1|||||||redis||pv-1||||||
Deployment|redis-sentinel|foreign-app|foreign-1|kubefactory|other_group|||||||||||||
EOF
    printf 'PersistentVolume||pv-1|pv-uid||||||||||redis-sentinel|redis-data-redis-node-0|pvc-1|Delete|openebs.io/local|/shared/openebs/pvc-1\n' > "${KF_LIFECYCLE_PVS}"
}

fixture
bash "${ROOT}/scripts/steps/components/uninstall-component.sh" redis_sentinel retain > "${TMP}/out"
grep -F 'delete StatefulSet redis-node' "${KF_LIFECYCLE_TRACE}" >/dev/null
grep -F 'delete Pod redis-node-0' "${KF_LIFECYCLE_TRACE}" >/dev/null
if grep -E 'delete (Secret|ConfigMap|PersistentVolume|pvc|namespace|crd)|helm uninstall|delete Deployment foreign-app' "${KF_LIFECYCLE_TRACE}"; then exit 1; fi
grep -F '均已保留' "${TMP}/out" >/dev/null

fixture
KF_LIFECYCLE_HELM_MAJOR=4 bash "${ROOT}/scripts/steps/components/uninstall-component.sh" redis_sentinel retain > "${TMP}/out"
! grep -q '^helm list .*--all' "${KF_LIFECYCLE_TRACE}"
KF_LIFECYCLE_HELM_MAJOR=4 bash "${ROOT}/scripts/verify/components/verify-uninstall-component.sh" > "${TMP}/verify-out"

# 旧品牌 release、标签及其 UID 子资源可安全卸载，凭据/PVC仍保留。
fixture
sed -i -e 's/|redis|redis-sentinel/|kubefoundry-redis|redis-sentinel/g' \
    -e 's/|kubefactory|redis_sentinel/|kubefoundry|redis_sentinel/g' "${KF_LIFECYCLE_INVENTORY}"
printf 'Service|redis-sentinel|legacy-direct-service|legacy-service-uid|kubefoundry|redis_sentinel||||||||||||||||\n' >> "${KF_LIFECYCLE_INVENTORY}"
if KF_LIFECYCLE_BRAND=kubefoundry KF_LIFECYCLE_RELEASE=kubefoundry-redis \
    bash "${ROOT}/scripts/verify/components/verify-uninstall-component.sh" > "${TMP}/verify-out" 2>&1; then exit 1; fi
KF_LIFECYCLE_BRAND=kubefoundry KF_LIFECYCLE_RELEASE=kubefoundry-redis \
    bash "${ROOT}/scripts/steps/components/uninstall-component.sh" redis_sentinel retain > "${TMP}/out"
grep -F 'delete StatefulSet redis-node' "${KF_LIFECYCLE_TRACE}" >/dev/null
grep -F 'delete Service legacy-direct-service' "${KF_LIFECYCLE_TRACE}" >/dev/null
! grep -E 'delete (Secret|ConfigMap|PersistentVolume|pvc|namespace|crd)|helm uninstall|delete Deployment foreign-app' "${KF_LIFECYCLE_TRACE}"
KF_LIFECYCLE_BRAND=kubefoundry KF_LIFECYCLE_RELEASE=kubefoundry-redis \
    bash "${ROOT}/scripts/verify/components/verify-uninstall-component.sh" > "${TMP}/verify-out"

# 控制器替换 Pod 时，清单中的对象可能在读取身份或更新标签期间消失。
fixture
KF_LIFECYCLE_GONE_ON_GET=1 bash "${ROOT}/scripts/steps/components/uninstall-component.sh" redis_sentinel retain > "${TMP}/out"
fixture
KF_LIFECYCLE_GONE_ON_LABEL=1 bash "${ROOT}/scripts/steps/components/uninstall-component.sh" redis_sentinel retain > "${TMP}/out"
grep -F -- '--resource-version=7' "${KF_LIFECYCLE_TRACE}" >/dev/null

# 最终 DELETE 也可能遇到清单读取后已消失的 Pod，明确 NotFound 可以安全收敛。
fixture
KF_LIFECYCLE_GONE_ON_DELETE=Pod bash "${ROOT}/scripts/steps/components/uninstall-component.sh" redis_sentinel retain > "${TMP}/out"
grep -F 'kubectl-delete-uid Pod redis-node-0 pod-1' "${KF_LIFECYCLE_TRACE}" >/dev/null

# 同名替代对象必须由 apiserver 的原子 UID 前置条件拒绝，且停止后续数据清除。
for replaced_kind in StatefulSet Pod PersistentVolumeClaim; do
    fixture
    if KF_LIFECYCLE_REPLACE_ON_DELETE="${replaced_kind}" bash "${ROOT}/scripts/steps/components/uninstall-component.sh" redis_sentinel clear > "${TMP}/out" 2>&1; then exit 1; fi
    grep -F 'UID 条件删除失败' "${TMP}/out" >/dev/null
    grep -F '|foreign-replacement-uid|foreign-manager|foreign-group|' "${KF_LIFECYCLE_INVENTORY}" >/dev/null
    if grep -E 'kubectl delete pvc |wait --for=delete pv/' "${KF_LIFECYCLE_TRACE}"; then exit 1; fi
done

# 已明确收到 UID 冲突时，即使替代对象随后消失，也不能吞掉冲突并继续数据清除。
fixture
if KF_LIFECYCLE_CONFLICT_THEN_GONE=Pod bash "${ROOT}/scripts/steps/components/uninstall-component.sh" redis_sentinel clear > "${TMP}/out" 2>&1; then exit 1; fi
grep -F 'UID 条件删除失败' "${TMP}/out" >/dev/null
if grep -F 'kubectl delete pvc ' "${KF_LIFECYCLE_TRACE}"; then exit 1; fi

# 原对象删除已受理但等待期间被同名替换，同样立即失败，不继续删除 PVC。
fixture
if KF_LIFECYCLE_REPLACE_AFTER_DELETE=StatefulSet bash "${ROOT}/scripts/steps/components/uninstall-component.sh" redis_sentinel clear > "${TMP}/out" 2>&1; then exit 1; fi
grep -F '删除等待期间资源身份已变化' "${TMP}/out" >/dev/null
grep -F '|foreign-after-delete-uid|' "${KF_LIFECYCLE_INVENTORY}" >/dev/null
if grep -F 'kubectl delete pvc ' "${KF_LIFECYCLE_TRACE}"; then exit 1; fi

# 模板更新同样必须绑定原 UID，不能把受管标签写入同名外来控制器。
for replaced_kind in StatefulSet DaemonSet; do
    fixture
    if [ "${replaced_kind}" = DaemonSet ]; then
        printf 'DaemonSet|redis-sentinel|redis-extra-daemon|daemon-1|kubefactory|redis_sentinel||||||||||||||||\n' >> "${KF_LIFECYCLE_INVENTORY}"
    fi
    if KF_LIFECYCLE_REPLACE_ON_PATCH="${replaced_kind}" bash "${ROOT}/scripts/steps/components/uninstall-component.sh" redis_sentinel clear > "${TMP}/out" 2>&1; then exit 1; fi
    grep -F '模板 UID 条件更新失败' "${TMP}/out" >/dev/null
    grep -F '|foreign-patch-replacement-uid|foreign-manager|foreign-group|' "${KF_LIFECYCLE_INVENTORY}" >/dev/null
    if grep -E 'kubectl-patch-applied '"${replaced_kind}"' | (label|delete) ' "${KF_LIFECYCLE_TRACE}"; then exit 1; fi
done

fixture
if KF_LIFECYCLE_PATCH_EXIT=7 bash "${ROOT}/scripts/steps/components/uninstall-component.sh" redis_sentinel retain > "${TMP}/out" 2>&1; then exit 1; fi
grep -F '模板 UID 条件更新失败' "${TMP}/out" >/dev/null
if grep -E ' (label|delete) ' "${KF_LIFECYCLE_TRACE}"; then exit 1; fi

fixture
if KF_LIFECYCLE_LABEL_EXIT=7 bash "${ROOT}/scripts/steps/components/uninstall-component.sh" redis_sentinel retain > "${TMP}/out" 2>&1; then exit 1; fi
grep -F '运行资源标签更新失败' "${TMP}/out" >/dev/null
if grep ' delete ' "${KF_LIFECYCLE_TRACE}"; then exit 1; fi

fixture
if KF_LIFECYCLE_IDENTITY_EXIT=7 bash "${ROOT}/scripts/steps/components/uninstall-component.sh" redis_sentinel retain > "${TMP}/out" 2>&1; then exit 1; fi
if grep -E ' (label|delete) ' "${KF_LIFECYCLE_TRACE}"; then exit 1; fi

fixture
if KF_LIFECYCLE_REPLACED_UID=1 bash "${ROOT}/scripts/steps/components/uninstall-component.sh" redis_sentinel retain > "${TMP}/out" 2>&1; then exit 1; fi
grep -F '运行资源身份已变化' "${TMP}/out" >/dev/null
if grep -E ' (label|delete) ' "${KF_LIFECYCLE_TRACE}"; then exit 1; fi

fixture
bash "${ROOT}/scripts/steps/components/uninstall-component.sh" redis_sentinel clear > "${TMP}/out"
grep -F 'delete pvc redis-data-redis-node-0' "${KF_LIFECYCLE_TRACE}" >/dev/null
grep -F 'wait --for=delete pv/pv-1' "${KF_LIFECYCLE_TRACE}" >/dev/null
if grep -E 'delete (Secret|ConfigMap|pv )|helm uninstall' "${KF_LIFECYCLE_TRACE}"; then exit 1; fi

fixture
printf 'Pod|redis-sentinel|shared-consumer|external-pod||||||redis-data-redis-node-0,|||||||||\n' >> "${KF_LIFECYCLE_INVENTORY}"
if bash "${ROOT}/scripts/steps/components/uninstall-component.sh" redis_sentinel clear > "${TMP}/out" 2>&1; then exit 1; fi
grep -F '其他工作负载引用' "${TMP}/out" >/dev/null
if grep ' delete ' "${KF_LIFECYCLE_TRACE}"; then exit 1; fi

fixture
sed -i 's/|pvc-1|Delete|/|other-pvc|Delete|/' "${KF_LIFECYCLE_PVS}"
if bash "${ROOT}/scripts/steps/components/uninstall-component.sh" redis_sentinel clear > "${TMP}/out" 2>&1; then exit 1; fi
grep -F 'PV 缺少独占声明' "${TMP}/out" >/dev/null
if grep ' delete ' "${KF_LIFECYCLE_TRACE}"; then exit 1; fi

fixture
sed -i 's/|Delete|/|Retain|/' "${KF_LIFECYCLE_PVS}"
if bash "${ROOT}/scripts/steps/components/uninstall-component.sh" redis_sentinel clear > "${TMP}/out" 2>&1; then exit 1; fi
if grep ' delete ' "${KF_LIFECYCLE_TRACE}"; then exit 1; fi

fixture
if KF_LIFECYCLE_GROUP=other_group bash "${ROOT}/scripts/steps/components/uninstall-component.sh" redis_sentinel retain > "${TMP}/out" 2>&1; then exit 1; fi
grep -F 'Helm release 不属于当前受管组件' "${TMP}/out" >/dev/null
if grep ' delete ' "${KF_LIFECYCLE_TRACE}"; then exit 1; fi

fixture
if KF_LIFECYCLE_API_EXIT=1 bash "${ROOT}/scripts/steps/components/uninstall-component.sh" redis_sentinel retain > "${TMP}/out" 2>&1; then exit 1; fi
if grep ' delete ' "${KF_LIFECYCLE_TRACE}"; then exit 1; fi

fixture
if KF_LIFECYCLE_DELETE_EXIT=7 bash "${ROOT}/scripts/steps/components/uninstall-component.sh" redis_sentinel clear > "${TMP}/out" 2>&1; then exit 1; fi
if grep -F 'delete pvc ' "${KF_LIFECYCLE_TRACE}"; then exit 1; fi

fixture
if KF_COMPONENT_GROUP_KEY=nfs bash "${ROOT}/scripts/steps/components/uninstall-component.sh" nfs clear > "${TMP}/out" 2>&1; then exit 1; fi
grep -F '拒绝清除' "${TMP}/out" >/dev/null
if grep ' delete ' "${KF_LIFECYCLE_TRACE}"; then exit 1; fi

fixture
if KF_COMPONENT_GROUP_KEY=prometheus bash "${ROOT}/scripts/steps/components/uninstall-component.sh" prometheus clear > "${TMP}/out" 2>&1; then exit 1; fi
grep -F '拒绝清除' "${TMP}/out" >/dev/null
if grep -E ' (delete|scale|patch) ' "${KF_LIFECYCLE_TRACE}"; then exit 1; fi

fixture
KF_LIFECYCLE_SPAWN_POD=1 bash "${ROOT}/scripts/steps/components/uninstall-component.sh" redis_sentinel retain > "${TMP}/out"
grep -F 'delete Pod redis-node-late' "${KF_LIFECYCLE_TRACE}" >/dev/null
template_wait=$(awk '/wait --for=jsonpath=/ {print NR; exit}' "${KF_LIFECYCLE_TRACE}")
stateful_delete=$(awk '/delete StatefulSet redis-node/ {print NR; exit}' "${KF_LIFECYCLE_TRACE}")
[ -n "${template_wait}" ] && [ "${template_wait}" -lt "${stateful_delete}" ]

fixture
if KF_LIFECYCLE_OBSERVED_EXIT=1 bash "${ROOT}/scripts/steps/components/uninstall-component.sh" redis_sentinel retain > "${TMP}/out" 2>&1; then exit 1; fi
if grep ' delete ' "${KF_LIFECYCLE_TRACE}"; then exit 1; fi

fixture
printf 'Job|redis-sentinel|active-extra-job|extra-job|kubefactory|redis_sentinel||||||||||||||||\n' >> "${KF_LIFECYCLE_INVENTORY}"
if bash "${ROOT}/scripts/steps/components/uninstall-component.sh" redis_sentinel retain > "${TMP}/out" 2>&1; then exit 1; fi
grep -F '未结束的 Job' "${TMP}/out" >/dev/null
if grep -E ' (delete|scale|patch|label) ' "${KF_LIFECYCLE_TRACE}"; then exit 1; fi

# Operator CR/凭据保留。Operator 所属 Pod 必须完全终止后才可删除 Tenant 工作负载。
operator_fixture() {
    fixture
    : > "${KF_LIFECYCLE_PVS}"
    cat > "${KF_LIFECYCLE_INVENTORY}" <<'EOF'
Deployment|kubemate-system|minio-operator|operator-deploy|kubefactory|storage_observability|||||||||||||||
ReplicaSet|kubemate-system|minio-operator-abc|operator-rs|||||operator-deploy,||||||||||||
Pod|kubemate-system|minio-operator-abc-xyz|operator-pod|||||operator-rs,||||||||||||
Tenant|kubemate-system|kubemate-minio|tenant-uid|kubefactory|storage_observability|||||||||||||||
StatefulSet|kubemate-system|kubemate-minio-pool-0|tenant-sts|||||tenant-uid,||||||||||||
Pod|kubemate-system|kubemate-minio-pool-0-0|tenant-pod|||||tenant-sts,||||||||||||
Secret|kubemate-system|tenant-config|tenant-secret|kubefactory|storage_observability|||||||||||||||
EOF
}
operator_fixture
KF_COMPONENT_GROUP_KEY=storage_observability KF_LIFECYCLE_NAMESPACE=kubemate-system bash "${ROOT}/scripts/steps/components/uninstall-component.sh" storage_observability retain > "${TMP}/out"
grep -F 'kubectl-patch-uid Deployment minio-operator operator-deploy' "${KF_LIFECYCLE_TRACE}" >/dev/null
operator_wait=$(awk '/wait --for=delete pod\/minio-operator-abc-xyz/ {print NR}' "${KF_LIFECYCLE_TRACE}")
tenant_delete=$(awk '/delete StatefulSet kubemate-minio-pool-0/ {print NR}' "${KF_LIFECYCLE_TRACE}")
[ -n "${operator_wait}" ] && [ "${operator_wait}" -lt "${tenant_delete}" ]
if grep -E 'delete (Tenant|Secret|ConfigMap|PersistentVolume)|helm uninstall' "${KF_LIFECYCLE_TRACE}"; then exit 1; fi
grep -F 'Tenant|' "${KF_LIFECYCLE_INVENTORY}" >/dev/null

operator_fixture
if KF_COMPONENT_GROUP_KEY=storage_observability KF_LIFECYCLE_REPLACE_ON_PATCH=Deployment \
        bash "${ROOT}/scripts/steps/components/uninstall-component.sh" storage_observability retain > "${TMP}/out" 2>&1; then exit 1; fi
grep -F 'Deployment UID 条件缩容失败' "${TMP}/out" >/dev/null
grep -F '|foreign-patch-replacement-uid|foreign-manager|foreign-group|' "${KF_LIFECYCLE_INVENTORY}" >/dev/null
if grep -E 'kubectl-patch-applied | (label|delete|rollout) ' "${KF_LIFECYCLE_TRACE}"; then exit 1; fi

operator_fixture
if KF_COMPONENT_GROUP_KEY=storage_observability KF_LIFECYCLE_SCALE_EXIT=7 \
        bash "${ROOT}/scripts/steps/components/uninstall-component.sh" storage_observability retain > "${TMP}/out" 2>&1; then exit 1; fi
grep -F 'Deployment UID 条件缩容失败' "${TMP}/out" >/dev/null
if grep -E 'kubectl-patch-applied | (label|delete|rollout) ' "${KF_LIFECYCLE_TRACE}"; then exit 1; fi

operator_fixture
if KF_COMPONENT_GROUP_KEY=storage_observability KF_LIFECYCLE_WAIT_EXIT=1 bash "${ROOT}/scripts/steps/components/uninstall-component.sh" storage_observability retain > "${TMP}/out" 2>&1; then exit 1; fi
if grep ' delete ' "${KF_LIFECYCLE_TRACE}"; then exit 1; fi

operator_fixture
# HPA 不属于本组时，也不能让它继续恢复 Operator 副本。
printf 'HorizontalPodAutoscaler|kubemate-system|foreign-hpa|hpa||||||||||||||||Deployment|minio-operator\n' >> "${KF_LIFECYCLE_INVENTORY}"
if KF_COMPONENT_GROUP_KEY=storage_observability bash "${ROOT}/scripts/steps/components/uninstall-component.sh" storage_observability retain > "${TMP}/out" 2>&1; then exit 1; fi
grep -F 'HPA 仍会调整' "${TMP}/out" >/dev/null
if grep -E ' (delete|scale|patch) ' "${KF_LIFECYCLE_TRACE}"; then exit 1; fi

operator_fixture
sed -i '/^Deployment|/d' "${KF_LIFECYCLE_INVENTORY}"
if KF_COMPONENT_GROUP_KEY=storage_observability bash "${ROOT}/scripts/steps/components/uninstall-component.sh" storage_observability retain > "${TMP}/out" 2>&1; then exit 1; fi
grep -F '无法确认受管 Operator' "${TMP}/out" >/dev/null
if grep -E ' (delete|scale|patch) ' "${KF_LIFECYCLE_TRACE}"; then exit 1; fi

fixture
bash "${ROOT}/scripts/steps/components/uninstall-component.sh" redis_sentinel retain > "${TMP}/out"
bash "${ROOT}/scripts/verify/components/verify-uninstall-component.sh" > "${TMP}/verify-out"
grep -F '持久化数据按任务选择处理' "${TMP}/verify-out" >/dev/null

fixture
set +e
bash "${ROOT}/scripts/verify/components/verify-uninstall-component.sh" > "${TMP}/verify-out" 2>&1
verify_code=$?
set -e
[ "${verify_code}" -eq 20 ]
grep -F '组件受管运行资源仍然存在' "${TMP}/verify-out" >/dev/null

operator_fixture
sed -i -E '/minio-operator|tenant-pod/d' "${KF_LIFECYCLE_INVENTORY}"
set +e
KF_COMPONENT_GROUP_KEY=storage_observability bash "${ROOT}/scripts/verify/components/verify-uninstall-component.sh" > "${TMP}/verify-out" 2>&1
verify_code=$?
set -e
[ "${verify_code}" -eq 20 ]
grep -F 'StatefulSet/kubemate-minio-pool-0' "${TMP}/verify-out" >/dev/null
sed -i '/^StatefulSet|/d' "${KF_LIFECYCLE_INVENTORY}"
KF_COMPONENT_GROUP_KEY=storage_observability bash "${ROOT}/scripts/verify/components/verify-uninstall-component.sh" > "${TMP}/verify-out"

fixture
set +e
KF_LIFECYCLE_LIST_EXIT=7 bash "${ROOT}/scripts/verify/components/verify-uninstall-component.sh" > "${TMP}/verify-out" 2>&1
verify_code=$?
set -e
[ "${verify_code}" -eq 20 ]

printf '组件生命周期真实 Shell stub 回归通过\n'
