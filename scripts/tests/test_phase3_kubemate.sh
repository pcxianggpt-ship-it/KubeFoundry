#!/bin/bash
set -o errexit -o nounset -o pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
TMP=$(mktemp -d)
trap 'rm -rf -- "${TMP}"' EXIT
BIN="${TMP}/bin"
MEDIA="${TMP}/media"
RESOURCES="${TMP}/resources"
KUBE_DIR="${TMP}/kube"
mkdir -p "${BIN}" "${MEDIA}" "${RESOURCES}" "${KUBE_DIR}" "${TMP}/k8s-home"

cat > "${MEDIA}/kubemate-crds.yml" <<'EOF'
apiVersion: apiextensions.k8s.io/v1
kind: CustomResourceDefinition
metadata:
  name: users.example.io
EOF

cat > "${MEDIA}/kubemate-resources.yml" <<'EOF'
kind: Deployment
apiVersion: apps/v1
metadata:
  name: kubemate-appx
  namespace: kubemate-system
spec:
  template:
    spec:
      hostAliases:
        - ip: 192.168.0.1
          hostnames:
            - "k8sc1"
---
apiVersion: v1
kind: ConfigMap
metadata:
  name: kubemate-application
  namespace: kubemate-system
data:
  application-docker.yml: |-

    k8s:
      prometheus:
        disk-root: /media-original
EOF

cat > "${MEDIA}/publish-kubemate.yaml" <<'EOF'
apiVersion: apps/v1
kind: DaemonSet
metadata:
  name: log-download
  namespace: kubemate-system
spec:
  selector:
    matchLabels:
      app: log-download
  template:
    metadata:
      labels:
        app: log-download
    spec:
      containers:
        - name: log-download
          image: example/log-download:test
EOF

printf 'apiVersion: v1\n' > "${KUBE_DIR}/admin.conf"

cat > "${BIN}/df" <<'EOF'
#!/bin/bash
if [ "${KF_TEST_DF_FAILURE:-0}" = 1 ]; then
    exit 1
fi
printf 'Filesystem 1024-blocks Used Available Capacity Mounted on\n'
if [ "${KF_TEST_DF_EMPTY:-0}" = 1 ]; then
    exit 0
fi
printf '/dev/test 100000 1000 99000 2%% %s\n' "${KF_TEST_DF_MOUNT:-/data}"
EOF

cat > "${BIN}/kubectl" <<'EOF'
#!/bin/bash
printf '%s\n' "$*" >> "${KF_KUBEMATE_KUBECTL_LOG}"

if [ "${KF_TEST_APPLY_FAILURE:-0}" = 1 ] \
    && [[ "$*" =~ ^apply\ -f\ .*/kubemate-resources\.yml$ ]]; then
    printf 'simulated resource apply failure\n' >&2
    exit 1
fi
if [ "${KF_TEST_PUBLISH_APPLY_FAILURE:-0}" = 1 ] \
    && [[ "$*" =~ ^apply\ -f\ .*/publish-kubemate\.yaml$ ]]; then
    printf 'simulated publish apply failure\n' >&2
    exit 1
fi
if [ "${KF_TEST_CONFIG_PATCH_FAILURE:-0}" = 1 ] \
    && [[ "$*" == "patch deployment kubemate-appx "* ]]; then
    printf 'simulated config rollout failure\n' >&2
    exit 1
fi
if [ "${KF_TEST_MISSING_ROLE:-0}" = 1 ] \
    && [[ "$*" == *"get kmrole deployment -n kubemate-system"* ]]; then
    exit 1
fi
if [ "${KF_TEST_DAEMONSET_MISSING:-0}" = 1 ] \
    && [[ "$*" == *"get daemonset log-download"* ]]; then
    exit 1
fi
if [ "${KF_TEST_DAEMONSET_ROLLOUT_FAILURE:-0}" = 1 ] \
    && [[ "$*" == *"rollout status daemonset/log-download"* ]]; then
    printf 'simulated DaemonSet rollout failure\n' >&2
    exit 1
fi

if [[ "$*" == *"get configmap kubemate-application"* ]]; then
    if [ "${KF_TEST_OMIT_DISK_ROOT:-0}" = 1 ]; then
        printf 'k8s:\n  prometheus:\n    step: 60\n'
        exit 0
    fi
    printf 'k8s:\n  prometheus:\n    disk-root: %s/\n' "${KF_TEST_RUNTIME_DISK_ROOT:-/data}"
    exit 0
fi
if [[ "$*" == *"get -f "*"kubemate-crds.yml -o name"* ]]; then
    printf 'customresourcedefinition.apiextensions.k8s.io/users.example.io\n'
fi
exit 0
EOF

chmod +x "${BIN}/df" "${BIN}/kubectl"
export PATH="${BIN}:${PATH}"
export PROJECT_ROOT="${ROOT}"
export KF_COMPONENT_RESOURCE_DIR="${RESOURCES}"
export KF_COMPONENT_GROUP_KEY=kubemate
export KF_PRIMARY_CONTROL_IP=10.0.0.10
export KUBECONFIG="${KUBE_DIR}/admin.conf"
export KF_KUBECONFIG="${KUBECONFIG}"
export KF_KUBEMATE_KUBECTL_LOG="${TMP}/kubectl.log"
export KF_K8S_HOME="${TMP}/k8s-home"
export KF_NODE_HOSTNAME=cp-a
export KF_NODE_IP=10.0.0.10
export KF_NODE_ROLE=control_plane
export KF_NFS_SERVER=10.0.0.10
log_info() { :; }
log_success() { :; }
log_warn() { :; }
log_error() { printf '%s\n' "$*" >&2; }
export -f log_info log_success log_warn log_error

write_resources() {
    rm -rf -- "${RESOURCES}"
    mkdir -p "${RESOURCES}"
    cp -- "${MEDIA}/kubemate-crds.yml" "${MEDIA}/kubemate-resources.yml" \
        "${MEDIA}/publish-kubemate.yaml" "${RESOURCES}/"
}

install_script="${ROOT}/scripts/steps/phase3_ecosystem/31-install-kubemate-ui.sh"
verify_script="${ROOT}/scripts/verify/phase3_ecosystem/verify-31-install-kubemate-ui.sh"

write_resources
export KF_TEST_DF_MOUNT=/data
export KF_TEST_RUNTIME_DISK_ROOT=/data
rm -f -- "${KF_KUBEMATE_KUBECTL_LOG}"
bash "${install_script}" > "${TMP}/install-default.log"

grep -Fxq -- 'create configmap kubemate-etc --namespace kubemate-system --from-file=k8s_config.yml='"${KUBECONFIG}"' --dry-run=client -o yaml' \
    "${KF_KUBEMATE_KUBECTL_LOG}"
grep -Fxq -- 'apply --server-side --field-manager=kubefoundry --force-conflicts -f '"${RESOURCES}"'/kubemate-crds.yml' \
    "${KF_KUBEMATE_KUBECTL_LOG}"
grep -Fxq -- 'wait --for=condition=Established customresourcedefinition.apiextensions.k8s.io/users.example.io --timeout 180s' \
    "${KF_KUBEMATE_KUBECTL_LOG}"
grep -Fxq -- 'apply -f '"${RESOURCES}"'/kubemate-resources.yml' "${KF_KUBEMATE_KUBECTL_LOG}"
grep -Fxq -- 'label --overwrite -f '"${RESOURCES}"'/kubemate-resources.yml app.kubernetes.io/managed-by=kubefoundry kubefoundry.io/component-group=kubemate' \
    "${KF_KUBEMATE_KUBECTL_LOG}"
grep -Fxq -- 'apply -f '"${RESOURCES}"'/publish-kubemate.yaml' "${KF_KUBEMATE_KUBECTL_LOG}"
grep -Fxq -- 'label --overwrite -f '"${RESOURCES}"'/publish-kubemate.yaml app.kubernetes.io/managed-by=kubefoundry kubefoundry.io/component-group=kubemate' \
    "${KF_KUBEMATE_KUBECTL_LOG}"
grep -Fxq -- 'get daemonset log-download --namespace kubemate-system' "${KF_KUBEMATE_KUBECTL_LOG}"
grep -Fxq -- 'rollout status daemonset/log-download --namespace kubemate-system --timeout=10m' \
    "${KF_KUBEMATE_KUBECTL_LOG}"

crd_apply_line=$(grep -nF -- 'apply --server-side --field-manager=kubefoundry --force-conflicts -f '"${RESOURCES}"'/kubemate-crds.yml' \
    "${KF_KUBEMATE_KUBECTL_LOG}" | cut -d: -f1)
crd_wait_line=$(grep -nF -- 'wait --for=condition=Established customresourcedefinition.apiextensions.k8s.io/users.example.io' \
    "${KF_KUBEMATE_KUBECTL_LOG}" | cut -d: -f1)
resource_apply_line=$(grep -nF -- 'apply -f '"${RESOURCES}"'/kubemate-resources.yml' "${KF_KUBEMATE_KUBECTL_LOG}" | cut -d: -f1)
publish_apply_line=$(grep -nF -- 'apply -f '"${RESOURCES}"'/publish-kubemate.yaml' "${KF_KUBEMATE_KUBECTL_LOG}" | cut -d: -f1)
[ "${crd_apply_line}" -lt "${crd_wait_line}" ]
[ "${crd_wait_line}" -lt "${resource_apply_line}" ]
[ "${resource_apply_line}" -lt "${publish_apply_line}" ]
! grep -Fxq -- 'apply -f '"${RESOURCES}" "${KF_KUBEMATE_KUBECTL_LOG}"
grep -Eq '^[[:space:]]*- ip: 10\.0\.0\.10[[:space:]]*$' "${RESOURCES}/kubemate-resources.yml"
grep -Fq -- 'disk-root: /data' "${RESOURCES}/kubemate-resources.yml"
grep -Fq -- 'disk-root: /media-original' "${MEDIA}/kubemate-resources.yml"
config_checksum=$(sha256sum "${RESOURCES}/kubemate-resources.yml" | awk '{print $1}')
grep -Fq -- "\"kubefoundry.io/config-sha256\":\"${config_checksum}\"" "${KF_KUBEMATE_KUBECTL_LOG}"
! grep -q -- '192.168.0.1' "${RESOURCES}/kubemate-resources.yml"
! grep -Eq 'ssh_exec|config_get|get_all_' "${install_script}"

bash "${verify_script}" > "${TMP}/verify-success.log"

write_resources
if KF_TEST_CONFIG_PATCH_FAILURE=1 bash "${install_script}" > "${TMP}/config-patch-failure.log" 2>&1; then
    printf 'config rollout failure was ignored\n' >&2
    exit 1
fi
grep -Fq 'simulated config rollout failure' "${TMP}/config-patch-failure.log"
grep -Fq -- 'get configmap kubemate-application -n kubemate-system -o jsonpath={.data.application-docker\.yml}' \
    "${KF_KUBEMATE_KUBECTL_LOG}"

if KF_TEST_MISSING_ROLE=1 bash "${verify_script}" > "${TMP}/verify-missing.log" 2>&1; then
    printf 'missing role verification unexpectedly passed\n' >&2
    exit 1
fi
grep -q 'Kubemate deployment 角色不存在' "${TMP}/verify-missing.log"

if KF_TEST_RUNTIME_DISK_ROOT=/wrong bash "${verify_script}" > "${TMP}/verify-mismatch.log" 2>&1; then
    printf 'disk-root mismatch verification unexpectedly passed\n' >&2
    exit 1
fi
grep -q 'Kubemate disk-root 与工作目录挂载点不一致' "${TMP}/verify-mismatch.log"

if KF_TEST_OMIT_DISK_ROOT=1 bash "${verify_script}" > "${TMP}/verify-missing-disk-root.log" 2>&1; then
    printf 'missing embedded disk-root verification unexpectedly passed\n' >&2
    exit 1
else
    verify_missing_disk_root_status=$?
fi
[ "${verify_missing_disk_root_status}" -eq 10 ]
grep -q 'Kubemate application ConfigMap 未包含嵌入的 disk-root' "${TMP}/verify-missing-disk-root.log"

if KF_TEST_DAEMONSET_ROLLOUT_FAILURE=1 bash "${verify_script}" > "${TMP}/verify-daemonset-failure.log" 2>&1; then
    printf 'DaemonSet rollout failure was ignored\n' >&2
    exit 1
fi
grep -q 'log-download DaemonSet 未就绪' "${TMP}/verify-daemonset-failure.log"

write_resources
export KF_TEST_DF_MOUNT=/srv/k8s
export KF_TEST_RUNTIME_DISK_ROOT=/srv/k8s
rm -f -- "${KF_KUBEMATE_KUBECTL_LOG}"
bash "${install_script}" > "${TMP}/install-custom.log"
grep -Fq -- 'disk-root: /srv/k8s' "${RESOURCES}/kubemate-resources.yml"
grep -Fq -- 'disk-root: /media-original' "${MEDIA}/kubemate-resources.yml"
bash "${verify_script}" > "${TMP}/verify-custom.log"

write_resources
rm -f -- "${RESOURCES}/publish-kubemate.yaml" "${KF_KUBEMATE_KUBECTL_LOG}"
if bash "${install_script}" > "${TMP}/missing-publish.log" 2>&1; then
    printf 'missing publish manifest was ignored\n' >&2
    exit 1
fi
[ ! -s "${KF_KUBEMATE_KUBECTL_LOG}" ]
grep -q 'Kubemate 发布清单不存在' "${TMP}/missing-publish.log"

write_resources
export KF_TEST_DF_FAILURE=1
rm -f -- "${KF_KUBEMATE_KUBECTL_LOG}"
if bash "${install_script}" > "${TMP}/df-failure.log" 2>&1; then
    printf 'df failure was ignored\n' >&2
    exit 1
fi
[ ! -s "${KF_KUBEMATE_KUBECTL_LOG}" ]
unset KF_TEST_DF_FAILURE

write_resources
export KF_TEST_DF_EMPTY=1
rm -f -- "${KF_KUBEMATE_KUBECTL_LOG}"
if bash "${install_script}" > "${TMP}/df-empty.log" 2>&1; then
    printf 'empty mountpoint was ignored\n' >&2
    exit 1
fi
[ ! -s "${KF_KUBEMATE_KUBECTL_LOG}" ]
unset KF_TEST_DF_EMPTY

write_resources
export KF_TEST_APPLY_FAILURE=1
rm -f -- "${KF_KUBEMATE_KUBECTL_LOG}"
if bash "${install_script}" > "${TMP}/apply-failure.log" 2>&1; then
    printf 'resource apply failure was ignored\n' >&2
    exit 1
fi
grep -q 'simulated resource apply failure' "${TMP}/apply-failure.log"
! grep -Fq -- 'label --overwrite -f '"${RESOURCES}"'/kubemate-resources.yml' "${KF_KUBEMATE_KUBECTL_LOG}"
! grep -Fq -- 'apply -f '"${RESOURCES}"'/publish-kubemate.yaml' "${KF_KUBEMATE_KUBECTL_LOG}"
unset KF_TEST_APPLY_FAILURE

write_resources
export KF_TEST_PUBLISH_APPLY_FAILURE=1
rm -f -- "${KF_KUBEMATE_KUBECTL_LOG}"
if bash "${install_script}" > "${TMP}/publish-apply-failure.log" 2>&1; then
    printf 'publish apply failure was ignored\n' >&2
    exit 1
fi
grep -q 'simulated publish apply failure' "${TMP}/publish-apply-failure.log"
grep -Fq -- 'label --overwrite -f '"${RESOURCES}"'/kubemate-resources.yml' "${KF_KUBEMATE_KUBECTL_LOG}"
! grep -Fq -- 'label --overwrite -f '"${RESOURCES}"'/publish-kubemate.yaml' "${KF_KUBEMATE_KUBECTL_LOG}"
! grep -Fq -- 'get daemonset log-download --namespace kubemate-system' "${KF_KUBEMATE_KUBECTL_LOG}"
unset KF_TEST_PUBLISH_APPLY_FAILURE

printf 'phase3 Kubemate tests passed\n'
