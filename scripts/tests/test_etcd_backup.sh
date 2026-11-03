#!/bin/bash
set -o errexit -o nounset -o pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
if [ "$(id -u)" != 0 ]; then printf 'SKIP: etcd backup permission fixtures require root\n'; exit 0; fi
TMP=$(mktemp -d)
trap 'rm -rf -- "${TMP}"' EXIT
SYSTEM_ROOT="${TMP}/root"
BIN="${TMP}/bin"
mkdir -p "${BIN}" "${SYSTEM_ROOT}/etc/kubernetes"
# 备份安装同样允许数据目录的祖先通过符号链接访问。
mkdir -p "${SYSTEM_ROOT}/home-real/k8s_install/etcd_root"
ln -s "${SYSTEM_ROOT}/home-real" "${SYSTEM_ROOT}/home"
touch "${SYSTEM_ROOT}/etc/kubernetes/admin.conf"

cat > "${BIN}/systemctl" <<'EOF'
#!/bin/bash
printf '%s\n' "$*" >> "${KF_ETCD_SYSTEMCTL_LOG}"
case "$*" in
  'start kubefactory-etcd-backup.service') [ "${KF_ETCD_SERVICE_FAIL:-0}" = 0 ] || exit 1 ;;
  'status kubefactory-etcd-backup.service '*) printf 'backup service failed\n'; exit 3 ;;
  *"show kubefactory-etcd-backup.service --property Result --value"*) printf 'success\n' ;;
esac
exit 0
EOF
cat > "${BIN}/journalctl" <<'EOF'
#!/bin/bash
printf 'etcd backup: Permission denied: %s\n' "${KF_ETCD_HOST_DATA_DIR}"
EOF
cat > "${BIN}/hostname" <<'EOF'
#!/bin/bash
printf 'cp-a\n'
EOF
cat > "${BIN}/kubectl" <<'EOF'
#!/bin/bash
printf '%s\n' "$*" >> "${KF_ETCD_KUBECTL_LOG}"
args="$*"
last="${!#}"
case "${args}" in
  *"get pods --selector component=etcd"*) printf 'etcd-cp-a\n' ;;
  *"get pod etcd-cp-a"*"volumeMounts"*) printf '%s' "${KF_ETCD_CONTAINER_DATA_DIR}" ;;
  *"get pod etcd-cp-a"*) printf '%s' "${KF_ETCD_HOST_DATA_DIR}" ;;
  *"snapshot save "*)
    last="${KF_ETCD_HOST_DATA_DIR}/${last##*/}"
    if [ "${KF_ETCD_SAVE_FAIL:-0}" = 1 ]; then
      printf 'partial-snapshot\n' > "${last}.part"
      printf 'Permission denied: %s\n' "${last}" >&2
      exit 13
    fi
    printf 'mock-etcd-snapshot:%s\n' "${last}" > "${last}" ;;
  *"etcdctl --write-out=json snapshot status"*)
    last="${KF_ETCD_HOST_DATA_DIR}/${last##*/}"
    [ -s "${last}" ] || exit 1
    printf '{"hash":1234,"revision":42,"totalKey":100,"totalSize":4096}\n' ;;
  *) : ;;
esac
exit 0
EOF
chmod +x "${BIN}"/*

export PATH="${BIN}:${PATH}"
export PROJECT_ROOT="${ROOT}"
export KF_SYSTEM_ROOT="${SYSTEM_ROOT}"
export KF_ETCD_SYSTEMCTL_LOG="${TMP}/systemctl.log"
export KF_ETCD_KUBECTL_LOG="${TMP}/kubectl.log"
export KF_ETCD_HOST_DATA_DIR="${SYSTEM_ROOT}/home/k8s_install/etcd_root"
export KF_ETCD_CONTAINER_DATA_DIR=/var/lib/etcd
log_info() { :; }
log_success() { :; }
log_warn() { :; }
log_error() { printf '%s\n' "$*" >&2; }
export -f log_info log_success log_warn log_error

backup_dir="${SYSTEM_ROOT}/var/backups/kubefactory/etcd"
mkdir -p "${backup_dir}"
chown 1001:1001 "${backup_dir}"
chmod 0755 "${backup_dir}"
bash "${ROOT}/scripts/steps/phase3_ecosystem/44-setup-etcd-backup.sh"
[ "$(stat -c '%u:%g %a' "${backup_dir}")" = '1001:1001 755' ]

backup_script="${SYSTEM_ROOT}/usr/local/libexec/kubefactory-etcd-backup.sh"
service_unit="${SYSTEM_ROOT}/etc/systemd/system/kubefactory-etcd-backup.service"
timer_unit="${SYSTEM_ROOT}/etc/systemd/system/kubefactory-etcd-backup.timer"
backup_dir="${SYSTEM_ROOT}/var/backups/kubefactory/etcd"

for target in "${backup_script}" "${service_unit}" "${timer_unit}"; do
    [ "$(head -n 1 "${target}")" = '# Managed by KubeFactory v0.3.2' ]
done
grep -Fq 'OnCalendar=*-*-* 02:10:00' "${timer_unit}"
grep -Fq "ExecStart=/bin/bash ${backup_script}" "${service_unit}"
grep -Fxq 'ProtectHome=read-only' "${service_unit}"
grep -Fxq 'ProtectSystem=strict' "${service_unit}"
grep -Fxq 'User=root' "${service_unit}"
grep -Fxq 'Group=root' "${service_unit}"
grep -Fxq 'UMask=0077' "${service_unit}"
grep -Fq "ReadWritePaths=${backup_dir} ${KF_ETCD_HOST_DATA_DIR} /run" "${service_unit}"
! grep -Eq 'crontab[[:space:]]+-e|etcdbak\.sh' \
    "${ROOT}/scripts/steps/phase3_ecosystem/44-setup-etcd-backup.sh"

mkdir -p "${backup_dir}"
printf 'user-owned\n' > "${backup_dir}/do-not-delete.txt"
chown 1001:1001 "${backup_dir}"
chmod 0775 "${backup_dir}"
for second in 01 02 03 04 05 06 07 08 09; do
    if command -v setpriv >/dev/null 2>&1; then
        KF_ETCD_BACKUP_TIMESTAMP="20260829T1200${second}Z" \
            setpriv --bounding-set=-chown,-fowner bash "${backup_script}"
    else
        KF_ETCD_BACKUP_TIMESTAMP="20260829T1200${second}Z" bash "${backup_script}"
    fi
done
[ "$(stat -c '%u:%g %a' "${backup_dir}")" = '1001:1001 775' ]
[ "$(stat -c '%u:%g %a' "${SYSTEM_ROOT}/run/kubefactory-etcd-backup")" = '0:0 700' ]
grep -q -- '--cache-dir=' "${KF_ETCD_KUBECTL_LOG}"

[ "$(find "${backup_dir}" -maxdepth 1 -type f -name 'kubefactory-etcd-*.db' | wc -l)" -eq 7 ]
[ ! -e "${backup_dir}/kubefactory-etcd-20260829T120001Z.db" ]
[ ! -e "${backup_dir}/kubefactory-etcd-20260829T120002Z.db" ]
[ -e "${backup_dir}/kubefactory-etcd-20260829T120009Z.db" ]
grep -Fqx 'user-owned' "${backup_dir}/do-not-delete.txt"
bash "${ROOT}/scripts/verify/phase3_ecosystem/verify-44-setup-etcd-backup.sh"

grep -q 'etcdctl --endpoints=https://127.0.0.1:2379' "${KF_ETCD_KUBECTL_LOG}"
! grep -q 'exec etcd-cp-a -c etcd -- env ' "${KF_ETCD_KUBECTL_LOG}"
grep -q 'etcdctl --write-out=json snapshot status' "${KF_ETCD_KUBECTL_LOG}"
[ -z "$(find "${KF_ETCD_HOST_DATA_DIR}" -maxdepth 1 -name '.kubefactory-etcd-*' -print -quit)" ]
grep -q 'enable --now kubefactory-etcd-backup.timer' "${KF_ETCD_SYSTEMCTL_LOG}"
grep -q 'start kubefactory-etcd-backup.service' "${KF_ETCD_SYSTEMCTL_LOG}"

if KF_ETCD_SERVICE_FAIL=1 bash "${ROOT}/scripts/steps/phase3_ecosystem/44-setup-etcd-backup.sh" >"${TMP}/failure.log" 2>&1; then
    printf '未报告备份服务启动失败\n' >&2; exit 1
fi
grep -Fq "Permission denied: ${KF_ETCD_HOST_DATA_DIR}" "${TMP}/failure.log"

if KF_ETCD_SAVE_FAIL=1 KF_ETCD_BACKUP_TIMESTAMP=20260829T120010Z bash "${backup_script}" >"${TMP}/save-failure.log" 2>&1; then
    printf '未报告容器快照写入失败\n' >&2; exit 1
else
    [ "$?" -eq 13 ]
fi
grep -Fq '保存 etcd 快照到 /var/lib/etcd/' "${TMP}/save-failure.log"
grep -Fq "备份目录=${backup_dir}" "${TMP}/save-failure.log"
[ -z "$(find "${KF_ETCD_HOST_DATA_DIR}" -maxdepth 1 -name '.kubefactory-etcd-*' -print -quit)" ]
[ ! -e "${backup_dir}/kubefactory-etcd-20260829T120010Z.db" ]

# 使用真实只读挂载复现权限失败，验证日志而不修改宿主挂载或已有快照。
if command -v unshare >/dev/null 2>&1 && unshare -m true 2>/dev/null; then
    if unshare --mount --propagation private bash -c '
        set -eu
        mount --bind "$1" "$1"
        mount -o remount,bind,ro "$1"
        exec bash "$2"
    ' -- "${backup_dir}" "${backup_script}" >"${TMP}/read-only.log" 2>&1; then
        printf '只读备份目录不应报告备份成功\n' >&2; exit 1
    fi
    grep -Fq "备份目录=${backup_dir}" "${TMP}/read-only.log"
    grep -Fq '目录不可读写、不可访问或文件系统只读' "${TMP}/read-only.log"
    grep -Fqx 'user-owned' "${backup_dir}/do-not-delete.txt"
fi

if command -v setpriv >/dev/null 2>&1; then
    if setpriv --reuid=65534 --regid=65534 --clear-groups bash -s < "${backup_script}" >"${TMP}/non-root.log" 2>&1; then
        printf '普通用户不应执行受管备份\n' >&2; exit 1
    fi
    grep -q '必须由 root 执行' "${TMP}/non-root.log"
fi

printf '# user file\n' > "${service_unit}"
if bash "${ROOT}/scripts/steps/phase3_ecosystem/44-setup-etcd-backup.sh" >/dev/null 2>&1; then
    printf '未拒绝非 KubeFactory 所有的 etcd systemd unit\n' >&2
    exit 1
fi

printf 'etcd backup tests passed\n'
