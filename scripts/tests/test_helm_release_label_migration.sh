#!/bin/bash

#===============================================================================
# 脚本名称：test_helm_release_label_migration.sh
# 功能：模拟 Helm 标签合并，验证旧摘要迁移后仍可按快照安全清理
# 作者：KubeFactory Team
# 版本：1.0.0
#===============================================================================
set -o errexit -o nounset -o pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
TMP=$(mktemp -d)
trap 'rm -rf -- "${TMP}"' EXIT
mkdir -p "${TMP}/bin" "${TMP}/resources"
export KF_LABEL_TEST_STATE="${TMP}/metadata.json" KF_LABEL_TEST_TRACE="${TMP}/trace"
export KF_COMPONENT_RESOURCE_DIR="${TMP}/resources" KF_COMPONENT_GROUP_KEY=openebs
export KF_COMPONENT_MEDIA_SHA256=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb
export KF_RESET_COMPONENT_GROUPS=openebs
export KF_RESET_HELM_RELEASE_CHECKSUMS="openebs=${KF_COMPONENT_MEDIA_SHA256}"
export KUBECONFIG="${TMP}/admin.conf"
touch "${KUBECONFIG}"
log_info() { :; }
log_success() { :; }
log_warn() { :; }
log_error() { printf '%s\n' "$*" >&2; }
export -f log_info log_success log_warn log_error
cat > "${TMP}/bin/helm" <<'EOF'
#!/bin/bash
printf '%s\n' "$*" >> "${KF_LABEL_TEST_TRACE}"
case "$1 ${2:-}" in
    'get metadata')
        if [ "${KF_LABEL_TEST_QUERY_ERROR:-0}" = 1 ]; then printf 'cluster unavailable\n' >&2; exit 1; fi
        if [ ! -f "${KF_LABEL_TEST_STATE}" ]; then printf 'Error: release: not found\n' >&2; exit 1; fi
        cat "${KF_LABEL_TEST_STATE}" ;;
    'upgrade --install')
        while [ "$1" != --labels ]; do shift; done
        python3 - "$2" <<'PY'
import json, os, sys
filename = os.environ['KF_LABEL_TEST_STATE']
metadata = json.load(open(filename)) if os.path.exists(filename) else {'labels': {}}
for item in sys.argv[1].split(','):
    key, value = item.split('=', 1)
    if value == 'null':
        metadata['labels'].pop(key, None)
    else:
        metadata['labels'][key] = value
with open(filename, 'w') as target:
    json.dump(metadata, target)
PY
        ;;
    'status openebs') exit 0 ;;
    'version --short') printf 'v4.0.0\n' ;;
    'uninstall openebs') : ;;
    *) exit 99 ;;
esac
EOF
printf '#!/bin/bash\nexit 0\n' > "${TMP}/bin/kubectl"
chmod +x "${TMP}/bin/helm" "${TMP}/bin/kubectl"
export PATH="${TMP}/bin:${PATH}"
source "${ROOT}/scripts/lib/phase3.sh"
phase3_init

fixture() {
    : > "${KF_LABEL_TEST_TRACE}"
    printf '{"labels":{"app.kubernetes.io/managed-by":"%s","kubefoundry.io/component-group":"%s","kubefoundry.io/media-sha256":"%s"}}\n' \
        "${1:-kubefoundry}" "${2:-openebs}" "${3:-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa}" > "${KF_LABEL_TEST_STATE}"
}
assert_migrated() {
    python3 - <<'PY'
import json, os
labels = json.load(open(os.environ['KF_LABEL_TEST_STATE']))['labels']
assert labels == {
    'app.kubernetes.io/managed-by': 'kubefactory',
    'kubefactory.io/component-group': 'openebs',
    'kubefactory.io/media-sha256': os.environ['KF_COMPONENT_MEDIA_SHA256'][:63],
}, labels
PY
    bash "${ROOT}/scripts/steps/reset/reset-kubemate-components.sh"
    grep -Fxq 'uninstall openebs --namespace kubemate-system --wait --timeout 10m' "${KF_LABEL_TEST_TRACE}"
}

# 旧品牌+旧介质升级到新介质：删除旧键，reset继续使用完整快照摘要进行保护。
fixture
phase3_helm_upgrade openebs kubemate-system ./chart.tgz
grep -Fq 'kubefoundry.io/component-group=null,kubefoundry.io/media-sha256=null' "${KF_LABEL_TEST_TRACE}"
assert_migrated

# 已经被旧代码升级过的混合标签也可在确认新品牌归属后收敛。
fixture kubefactory
python3 - <<'PY'
import json, os
filename = os.environ['KF_LABEL_TEST_STATE']
metadata = json.load(open(filename))
metadata['labels'].update({'kubefactory.io/component-group': 'openebs', 'kubefactory.io/media-sha256': 'c' * 63})
json.dump(metadata, open(filename, 'w'))
PY
phase3_helm_upgrade openebs kubemate-system ./chart.tgz
assert_migrated

# 归属、旧摘要格式或新介质证据不足都不能借迁移写入新标签。
for mode in foreign wrong_group invalid_checksum missing_new_checksum query_error; do
    fixture
    case "${mode}" in
        foreign) fixture external ;;
        wrong_group) fixture kubefoundry other_group ;;
        invalid_checksum) fixture kubefoundry openebs invalid ;;
    esac
    if (
        [ "${mode}" != missing_new_checksum ] || unset KF_COMPONENT_MEDIA_SHA256
        [ "${mode}" != query_error ] || export KF_LABEL_TEST_QUERY_ERROR=1
        phase3_helm_upgrade openebs kubemate-system ./chart.tgz
    ) > "${TMP}/error.log" 2>&1; then
        printf 'Helm 标签迁移未拒绝 %s\n' "${mode}" >&2; exit 1
    fi
    ! grep -q '^upgrade ' "${KF_LABEL_TEST_TRACE}"
done

# 新安装不产生旧标签，也不发送旧标签删除参数。
rm -f -- "${KF_LABEL_TEST_STATE}"
: > "${KF_LABEL_TEST_TRACE}"
phase3_helm_upgrade openebs kubemate-system ./chart.tgz
! grep '^upgrade ' "${KF_LABEL_TEST_TRACE}" | grep -Fq kubefoundry
assert_migrated
printf 'Helm release label migration tests passed\n'
