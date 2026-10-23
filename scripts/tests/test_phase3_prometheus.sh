#!/bin/bash
set -o errexit -o nounset -o pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
TMP=$(mktemp -d)
trap 'rm -rf -- "${TMP}"' EXIT
BIN="${TMP}/bin"
RESOURCE_DIR="${TMP}/resources"
mkdir -p "${BIN}" "${RESOURCE_DIR}"

cat > "${BIN}/kubectl" <<'EOF'
#!/bin/bash
printf '%s\n' "$*" >> "${KF_PROM_KUBECTL_LOG}"
for argument in "$@"; do
  if [ -f "${argument}" ] && grep -q '/data/k8s_install/prom_data' "${argument}"; then
    grep -q 'key: kubefactory.io/prometheus' "${argument}"
    : > "${KF_PROM_RENDERED_OK}"
    cp "${argument}" "${KF_PROM_RENDERED_COPY}"
  fi
done
case "$*" in
  'get pv prom-4j-pv-0 prom-4j-pv-1 '*)
    case "${KF_PROM_PV_MODE:-absent}" in
      legacy) printf 'prom-4j-pv-0|kubefoundry|<no value>|prometheus|kubefoundry.io/prometheus,\n' ;;
      unmanaged) printf 'prom-4j-pv-0|other|prometheus||kubefoundry.io/prometheus,\n' ;;
      conflict) printf 'prom-4j-pv-0|kubefoundry|other|prometheus|kubefoundry.io/prometheus,\n' ;;
    esac ;;
  *"get service alertmanager-operated"*)
    [ "${KF_PROM_ALERTMANAGER_MODE:-present}" != missing ] || exit 1
    if [ ! -f "${KF_PROM_ALERTMANAGER_CHECK_STATE}" ]; then
      touch "${KF_PROM_ALERTMANAGER_CHECK_STATE}"
      exit 1
    fi
    ;;
  "get nodes -l "*) printf 'node/k8sw1\nnode/k8sw2\n' ;;
  *"get prometheus k8s -n kubemate-system -o jsonpath="*) printf '2:2' ;;
esac
EOF
cat > "${BIN}/sleep" <<'EOF'
#!/bin/bash
exit 0
EOF
chmod +x "${BIN}/kubectl" "${BIN}/sleep"

export PATH="${BIN}:${PATH}"
export PROJECT_ROOT="${ROOT}"
export KF_COMPONENT_RESOURCE_DIR="${RESOURCE_DIR}"
export KF_COMPONENT_GROUP_KEY=prometheus
export KF_PROM_KUBECTL_LOG="${TMP}/kubectl.log"
export KF_PROM_RENDERED_OK="${TMP}/rendered-ok"
export KF_PROM_RENDERED_COPY="${TMP}/rendered-pv.yaml"
export KF_PROM_ALERTMANAGER_CHECK_STATE="${TMP}/alertmanager-service"
export KF_K8S_HOME="/data/k8s_install"
log_info() { :; }
log_success() { :; }
log_warn() { :; }
log_error() { printf '%s\n' "$*" >&2; }
export -f log_info log_success log_warn log_error

cp "${ROOT}/kube-media/03.setup_file/v1.30.14/prometheus/promlocal-pv.yaml" "${RESOURCE_DIR}/promlocal-pv.yaml"
mkdir -p \
    "${RESOURCE_DIR}/1-crd" \
    "${RESOURCE_DIR}/2-prometheusOperator" \
    "${RESOURCE_DIR}/3-prometheus" \
    "${RESOURCE_DIR}/4-nodeExporter" \
    "${RESOURCE_DIR}/5-kubeStateMetrics" \
    "${RESOURCE_DIR}/6-alertmanager" \
    "${RESOURCE_DIR}/7-kubernetesControlPlaneRule"
printf 'apiVersion: apps/v1\nkind: Deployment\n' > "${RESOURCE_DIR}/8-metrics-server-ha.yaml"

bash "${ROOT}/scripts/steps/phase3_ecosystem/38-install-prometheus.sh"

grep -Fxq -- 'label node/k8sw1 node/k8sw2 kubefactory.io/prometheus=true --overwrite=true' "${KF_PROM_KUBECTL_LOG}"
! grep -Fq 'kubefoundry.io/prometheus' "${KF_PROM_RENDERED_COPY}"
grep -Eq '^apply --server-side --field-manager=kubefactory --force-conflicts -f /tmp/' "${KF_PROM_KUBECTL_LOG}"
grep -Fxq -- "apply --server-side --field-manager=kubefactory --force-conflicts -f ${RESOURCE_DIR}/1-crd" "${KF_PROM_KUBECTL_LOG}"

expected=(
    "${RESOURCE_DIR}/2-prometheusOperator"
    "${RESOURCE_DIR}/3-prometheus"
    "${RESOURCE_DIR}/4-nodeExporter"
    "${RESOURCE_DIR}/5-kubeStateMetrics"
    "${RESOURCE_DIR}/6-alertmanager"
    "${RESOURCE_DIR}/7-kubernetesControlPlaneRule"
    "${RESOURCE_DIR}/8-metrics-server-ha.yaml"
)
previous_line=$(grep -nF -- "apply --server-side --field-manager=kubefactory --force-conflicts -f ${RESOURCE_DIR}/1-crd" "${KF_PROM_KUBECTL_LOG}" | cut -d: -f1)
for resource in "${expected[@]}"; do
    current_line=$(grep -nF -- "apply --server-side --field-manager=kubefactory --force-conflicts -f ${resource}" "${KF_PROM_KUBECTL_LOG}" | cut -d: -f1)
    [ "${current_line}" -gt "${previous_line}" ]
    previous_line="${current_line}"
done

test -f "${KF_PROM_RENDERED_OK}"
[ "$(grep -Fxc 'get service alertmanager-operated --namespace kubemate-system' "${KF_PROM_KUBECTL_LOG}")" -eq 2 ]
! grep -q -- '--for=create' "${KF_PROM_KUBECTL_LOG}"
grep -Fxq -- 'patch service alertmanager-operated --namespace kubemate-system --type=merge -p {"spec":{"publishNotReadyAddresses":true}}' \
    "${KF_PROM_KUBECTL_LOG}"
grep -Fq 'phase3_apply_managed' "${ROOT}/scripts/steps/phase3_ecosystem/38-install-prometheus.sh"
if grep -REn '^[[:space:]]{2}(creationTimestamp|managedFields|resourceVersion|uid):' \
    "${ROOT}/kube-media/03.setup_file/v1.30.14/prometheus"; then
    printf 'Prometheus 介质包含 Kubernetes 服务端导出字段\n' >&2
    exit 1
fi

export KF_KUBECONFIG="${TMP}/admin.conf"
export KF_VERIFY_COMMAND_TIMEOUT=30s
unset KF_VERIFY_ROLLOUT_TIMEOUT
: > "${KF_KUBECONFIG}"
bash "${ROOT}/scripts/verify/phase3_ecosystem/verify-38-install-prometheus.sh"

grep -Fq -- 'rollout status deployment/prometheus-operator --namespace kubemate-system --timeout=300s' "${KF_PROM_KUBECTL_LOG}"
grep -Fq -- 'rollout status statefulset/prometheus-k8s --namespace kubemate-system --timeout=300s' "${KF_PROM_KUBECTL_LOG}"
grep -Fq -- 'rollout status daemonset/node-exporter --namespace kubemate-system --timeout=300s' "${KF_PROM_KUBECTL_LOG}"
grep -Fq -- 'rollout status deployment/metrics-server --namespace kube-system --timeout=300s' "${KF_PROM_KUBECTL_LOG}"

# 已有受管 PV 保留旧调度键；新 PV 仍使用新键，未受管或冲突标签禁止覆盖。
KF_PROM_PV_MODE=legacy bash "${ROOT}/scripts/steps/phase3_ecosystem/38-install-prometheus.sh"
grep -Fq 'key: kubefoundry.io/prometheus' "${KF_PROM_RENDERED_COPY}"
grep -Fq 'key: kubefactory.io/prometheus' "${KF_PROM_RENDERED_COPY}"
grep -Fq 'label node/k8sw1 node/k8sw2 kubefoundry.io/prometheus=true --overwrite=true' "${KF_PROM_KUBECTL_LOG}"
for mode in unmanaged conflict; do
    prior_apply_count=$(grep -c '^apply ' "${KF_PROM_KUBECTL_LOG}")
    if KF_PROM_PV_MODE="${mode}" bash "${ROOT}/scripts/steps/phase3_ecosystem/38-install-prometheus.sh" > "${TMP}/pv-error.log" 2>&1; then exit 1; fi
    [ "$(grep -c '^apply ' "${KF_PROM_KUBECTL_LOG}")" = "${prior_apply_count}" ]
done

# Operator 未创建 Service 时应报错，不能继续打补丁或安装后续清单。
: > "${KF_PROM_KUBECTL_LOG}"
if KF_PROM_ALERTMANAGER_MODE=missing \
    bash "${ROOT}/scripts/steps/phase3_ecosystem/38-install-prometheus.sh" > "${TMP}/missing-service.log" 2>&1; then
    printf '未拒绝缺失的 Alertmanager Service\n' >&2
    exit 1
fi
grep -q 'Alertmanager 无头 Service 未创建' "${TMP}/missing-service.log"
! grep -q 'patch service alertmanager-operated' "${KF_PROM_KUBECTL_LOG}"
! grep -q "apply.*${RESOURCE_DIR}/7-kubernetesControlPlaneRule" "${KF_PROM_KUBECTL_LOG}"
printf 'phase3 Prometheus tests passed\n'
