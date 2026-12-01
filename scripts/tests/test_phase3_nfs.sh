#!/bin/bash
set -o errexit -o nounset -o pipefail

# NFS phase3 脚本的离线行为测试：无 SSH、重复执行不重复写入。
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
TMP=$(mktemp -d)
trap 'rm -rf -- "${TMP}"' EXIT
MOCK_BIN="${TMP}/bin"
mkdir -p "${MOCK_BIN}" "${TMP}/share" "${TMP}/mount"

cat > "${MOCK_BIN}/systemctl" <<'EOF'
#!/bin/bash
exit 0
EOF
cat > "${MOCK_BIN}/exportfs" <<'EOF'
#!/bin/bash
exit 0
EOF
cat > "${MOCK_BIN}/showmount" <<'EOF'
#!/bin/bash
printf '/srv/share *\n'
EOF
cat > "${MOCK_BIN}/findmnt" <<'EOF'
#!/bin/bash
[ "$*" = "-rn -o SOURCE,FSTYPE --mountpoint ${KF_NFS_WORKER_MOUNT_PATH}" ] || exit 2
[ -s "${TEST_MOUNT_STATE}" ] || exit 1
cat "${TEST_MOUNT_STATE}"
EOF
cat > "${MOCK_BIN}/mount" <<'EOF'
#!/bin/bash
if [ "${@: -1}" = "${KF_NFS_WORKER_MOUNT_PATH}" ]; then
    printf '%s\n' "$*" >> "${TEST_MOUNT_LOG}"
    [ "${TEST_MOUNT_FAILURE:-0}" -eq 0 ] || exit 1
    [ "${TEST_MOUNT_NO_STATE:-0}" -eq 0 ] || exit 0
    printf '%s nfs4\n' "${@: -2:1}" > "${TEST_MOUNT_STATE}"
fi
exit 0
EOF
cat > "${MOCK_BIN}/umount" <<'EOF'
#!/bin/bash
exit 0
EOF
cat > "${MOCK_BIN}/nerdctl" <<'EOF'
#!/bin/bash
printf '%s\n' "$*" >> "${KF_NERDCTL_LOG}"
exit 0
EOF
export PATH="${MOCK_BIN}:${PATH}"
chmod +x "${MOCK_BIN}"/*
export PROJECT_ROOT="${ROOT}"
export KF_COMPONENT_RESOURCE_DIR="${TMP}/resources"
export KF_NFS_SERVER=10.0.0.10
export KF_NFS_SHARE_PATH=/srv/share
export KF_NFS_WORKER_MOUNT_PATH="${TMP}/mount"
export KF_NFS_STORAGE_CLASS=nfs-storage
export KF_NFS_EXPORTS_FILE="${TMP}/exports"
export KF_NFS_FSTAB_FILE="${TMP}/fstab"
export TEST_MOUNT_STATE="${TMP}/mounted"
export TEST_MOUNT_LOG="${TMP}/mount.log"
export KF_NERDCTL_LOG="${TMP}/nerdctl.log"
export KF_NODE_IP=10.0.0.10
export KF_NODE_HOSTNAME=nfs-server
export KF_HELM_TIMEOUT=1s

log_info() { :; }
log_success() { :; }
log_warn() { :; }
log_error() { printf '%s\n' "$*" >&2; }
export -f log_info log_success log_warn log_error
source "${ROOT}/scripts/lib/phase3.sh"

export KF_NFS_EXPORTS_MODE=managed
bash "${ROOT}/scripts/steps/phase3_ecosystem/32-configure-nfs-exports.sh"
bash "${ROOT}/scripts/steps/phase3_ecosystem/32-configure-nfs-exports.sh"
test "$(grep -cF '# >>>KubeFactory NFS exports>>>' "${TMP}/exports")" -eq 1
! grep -En 'ssh_exec|config_get|get_all_' "${ROOT}/scripts/steps/phase3_ecosystem/32-configure-nfs-exports.sh"

bash "${ROOT}/scripts/steps/phase3_ecosystem/32-mount-nfs-workers.sh"
test ! -e "${TMP}/fstab"

export KF_NODE_IP=10.0.0.11
export KF_NFS_EXPORTS_MODE=external
worker_step="${ROOT}/scripts/steps/phase3_ecosystem/32-mount-nfs-workers.sh"
worker_verify="${ROOT}/scripts/verify/phase3_ecosystem/verify-32-mount-nfs-workers.sh"
manual_entry="10.0.0.10:/srv/share ${KF_NFS_WORKER_MOUNT_PATH} nfs4 rw,vers=4.1 0 0"
verify_exit() {
    local status=0
    bash "${worker_verify}" || status=$?
    test "${status}" -eq "$1"
}

# 未挂载：成功后才持久化，重复执行跳过 mount。
verify_exit 10
bash "${worker_step}"
verify_exit 0
bash "${worker_step}"
test "$(wc -l < "${TEST_MOUNT_LOG}")" -eq 1
grep -Fxq "10.0.0.10:/srv/share ${KF_NFS_WORKER_MOUNT_PATH} nfs defaults,_netdev 0 0" "${KF_NFS_FSTAB_FILE}"

# 已挂载且管理员已配置：保留原条目及选项，清理旧任务遗留的错误受管条目。
printf '%s\n' "${manual_entry}" '# >>>KubeFoundry NFS fstab>>>' \
    "10.0.0.99:/wrong ${KF_NFS_WORKER_MOUNT_PATH} nfs defaults 0 0" '# <<<KubeFoundry NFS fstab<<<' > "${KF_NFS_FSTAB_FILE}"
verify_exit 10
bash "${worker_step}"
verify_exit 0
test "$(grep -v '^#' "${KF_NFS_FSTAB_FILE}")" = "${manual_entry}"
test "$(wc -l < "${TEST_MOUNT_LOG}")" -eq 1
cp "${KF_NFS_FSTAB_FILE}" "${TMP}/original-fstab"
bash "${worker_step}"
cmp "${KF_NFS_FSTAB_FILE}" "${TMP}/original-fstab"

# 同来源挂载但未持久化：只补受管条目。
: > "${KF_NFS_FSTAB_FILE}"
verify_exit 10
bash "${worker_step}"
verify_exit 0
test "$(wc -l < "${TEST_MOUNT_LOG}")" -eq 1

# 已挂载不同来源或占用本地磁盘：报出实际与预期，fstab 不写入。
for actual_mount in '10.0.0.99:/other nfs4' '/dev/vdb xfs'; do
    printf '%s\n' "${actual_mount}" > "${TEST_MOUNT_STATE}"
    cp "${KF_NFS_FSTAB_FILE}" "${TMP}/original-fstab"
    verify_exit 20
    if bash "${worker_step}" > "${TMP}/result" 2>&1; then exit 1; fi
    grep -Fq "实际: ${actual_mount}，预期: 10.0.0.10:/srv/share" "${TMP}/result"
    cmp "${KF_NFS_FSTAB_FILE}" "${TMP}/original-fstab"
done

# 未挂载时，管理员条目有冲突或目录非空，均不挂载。
: > "${TEST_MOUNT_STATE}"
printf '10.0.0.99:/wrong %s/ nfs defaults 0 0\n' "${KF_NFS_WORKER_MOUNT_PATH}" > "${KF_NFS_FSTAB_FILE}"
cp "${KF_NFS_FSTAB_FILE}" "${TMP}/original-fstab"
if bash "${worker_step}"; then exit 1; fi
cmp "${KF_NFS_FSTAB_FILE}" "${TMP}/original-fstab"
printf '%s\n' "${manual_entry}" > "${KF_NFS_FSTAB_FILE}"
touch "${KF_NFS_WORKER_MOUNT_PATH}/local-data"
if bash "${worker_step}"; then exit 1; fi
test "$(wc -l < "${TEST_MOUNT_LOG}")" -eq 1
rm -- "${KF_NFS_WORKER_MOUNT_PATH}/local-data"
bash "${worker_step}"
verify_exit 0
grep -Fq -- '-t nfs4 -o rw,vers=4.1' "${TEST_MOUNT_LOG}"
test "$(cat "${KF_NFS_FSTAB_FILE}")" = "${manual_entry}"

# 挂载失败或挂载后检查失败时，均不写入新的 fstab 条目。
: > "${TEST_MOUNT_STATE}"
printf '# existing fstab\n' > "${KF_NFS_FSTAB_FILE}"
cp "${KF_NFS_FSTAB_FILE}" "${TMP}/original-fstab"
if TEST_MOUNT_FAILURE=1 bash "${worker_step}"; then exit 1; fi
cmp "${KF_NFS_FSTAB_FILE}" "${TMP}/original-fstab"
if TEST_MOUNT_NO_STATE=1 bash "${worker_step}"; then exit 1; fi
cmp "${KF_NFS_FSTAB_FILE}" "${TMP}/original-fstab"
! grep -En 'ssh_exec|config_get|get_all_' "${worker_step}"

bash "${ROOT}/scripts/steps/phase3_ecosystem/32-configure-nfs-exports.sh"
test "$(grep -cF '# >>>KubeFactory NFS exports>>>' "${TMP}/exports")" -eq 1

touch "${KF_COMPONENT_RESOURCE_DIR}/32-import-nfs-image"
bash "${ROOT}/scripts/steps/phase3_ecosystem/32-import-nfs-image.sh"
grep -Fxq -- '--namespace k8s.io load --input '"${KF_COMPONENT_RESOURCE_DIR}"'/32-import-nfs-image' \
    "${KF_NERDCTL_LOG}"
grep -Fxq -- '--namespace k8s.io tag harbor.amarsoft.com/k8s-deploy/nfs-subdir-external-provisioner:v4.0.2 registry:5000/nfs/nfs-subdir-external-provisioner:v4.0.2' \
    "${KF_NERDCTL_LOG}"
grep -Fxq -- '--namespace k8s.io push --insecure-registry registry:5000/nfs/nfs-subdir-external-provisioner:v4.0.2' \
    "${KF_NERDCTL_LOG}"
grep -Fq 'kubectl rollout restart deployment/nfs-subdir-external-provisioner' \
    "${ROOT}/scripts/steps/phase3_ecosystem/32-install-nfs.sh"

printf 'phase3 NFS tests passed\n'
