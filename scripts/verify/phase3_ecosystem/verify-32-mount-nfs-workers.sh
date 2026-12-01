#!/bin/bash

set -o nounset -o pipefail

missing() { printf '[INFO] %s\n' "$1"; exit 10; }
error() { printf '[ERROR] %s\n' "$1" >&2; exit 20; }
for variable in KF_NFS_SERVER KF_NFS_SHARE_PATH KF_NFS_WORKER_MOUNT_PATH; do
    [ -n "${!variable:-}" ] || error "验证缺少运行参数: ${variable}"
done
if [ "${KF_NFS_EXPORTS_MODE:-}" = managed ] && [ "${KF_NODE_IP:-}" = "${KF_NFS_SERVER}" ]; then
    printf '[SUCCESS] 受管 NFS 服务节点无需自挂载\n'
    exit 0
fi
command -v findmnt >/dev/null 2>&1 || error "验证工具不可用: findmnt"
mounted=$(timeout --foreground "${KF_VERIFY_COMMAND_TIMEOUT:-30s}" \
    findmnt -rn -o SOURCE,FSTYPE --mountpoint "${KF_NFS_WORKER_MOUNT_PATH}")
status=$?
case "${status}" in
    124|137) printf '[ERROR] 验证命令超时\n' >&2; exit 21 ;;
    0) ;;
    1) missing "NFS 工作节点挂载不存在: ${KF_NFS_WORKER_MOUNT_PATH}" ;;
    *) error "无法检查 NFS 挂载目录: ${KF_NFS_WORKER_MOUNT_PATH}" ;;
esac
expected_source="${KF_NFS_SERVER}:${KF_NFS_SHARE_PATH}"
if [ "${mounted}" != "${expected_source} nfs" ] && [ "${mounted}" != "${expected_source} nfs4" ]; then
    error "挂载目录已被占用: ${KF_NFS_WORKER_MOUNT_PATH}，实际: ${mounted}，预期: ${expected_source} (NFS)"
fi
if [ -f ./managed_config.sh ]; then
    source ./managed_config.sh || error "受管配置库加载失败"
else
    source "$(dirname "${BASH_SOURCE[0]}")/../../lib/managed_config.sh" || error "受管配置库加载失败"
fi
fstab_state=$(kf_nfs_fstab_state "${KF_NFS_FSTAB_FILE:-/etc/fstab}" "${expected_source}" "${KF_NFS_WORKER_MOUNT_PATH}" \
    '# >>>KubeFactory NFS fstab>>>' '# <<<KubeFactory NFS fstab<<<') || error "无法读取 NFS fstab 配置，或受管标记不完整"
case "${fstab_state}" in
    ready|ready-manual\ *) ;;
    conflict) error "fstab 对 ${KF_NFS_WORKER_MOUNT_PATH} 已有冲突或重复的非受管条目，预期: ${expected_source} (NFS)" ;;
    *) missing "NFS fstab 受管条目需要更新: ${KF_NFS_WORKER_MOUNT_PATH}" ;;
esac
printf '[SUCCESS] 当前 Worker NFS 挂载已就绪\n'
