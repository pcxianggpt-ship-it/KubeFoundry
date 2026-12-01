#!/bin/bash

#===============================================================================
# 脚本名称：32-mount-nfs-workers.sh
# 功能：在当前 Worker 节点幂等维护 NFS 挂载
# 版本：0.3.0
#===============================================================================

if [ -f "./phase3.sh" ]; then source "./phase3.sh"; else source "${PROJECT_ROOT}/scripts/lib/phase3.sh"; fi
if [ -f "./managed_config.sh" ]; then source "./managed_config.sh"; else source "${PROJECT_ROOT}/scripts/lib/managed_config.sh"; fi
phase3_init
: "${KF_NFS_SERVER:?缺少 NFS 服务地址}"
: "${KF_NFS_SHARE_PATH:?缺少 NFS 共享目录}"
: "${KF_NFS_WORKER_MOUNT_PATH:?缺少 Worker 挂载目录}"

if [ "${KF_NFS_EXPORTS_MODE:-}" = "managed" ] && [ "${KF_NODE_IP:-}" = "${KF_NFS_SERVER}" ]; then
    log_info "当前节点是受管 NFS 服务端，跳过自身 NFS 挂载以避免自挂载"
    exit 0
fi

managed_marker_begin="# >>>KubeFactory NFS fstab>>>"
managed_marker_end="# <<<KubeFactory NFS fstab<<<"
fstab_file="${KF_NFS_FSTAB_FILE:-/etc/fstab}"
expected_source="${KF_NFS_SERVER}:${KF_NFS_SHARE_PATH}"

command -v findmnt >/dev/null 2>&1 || { log_error "NFS 挂载需要 findmnt"; exit 1; }
mount_status=0
mounted=$(findmnt -rn -o SOURCE,FSTYPE --mountpoint "${KF_NFS_WORKER_MOUNT_PATH}") || mount_status=$?
if [ "${mount_status}" -gt 1 ]; then
    log_error "无法检查挂载目录: ${KF_NFS_WORKER_MOUNT_PATH}"
    exit 1
fi
if [ "${mount_status}" -eq 0 ] && [ "${mounted}" != "${expected_source} nfs" ] && [ "${mounted}" != "${expected_source} nfs4" ]; then
    log_error "挂载目录已被占用: ${KF_NFS_WORKER_MOUNT_PATH}，实际: ${mounted}，预期: ${expected_source} (NFS)"
    exit 1
fi

fstab_result=$(kf_nfs_fstab_state "${fstab_file}" "${expected_source}" "${KF_NFS_WORKER_MOUNT_PATH}" \
    "${managed_marker_begin}" "${managed_marker_end}") || {
    log_error "无法读取 NFS fstab 配置，或受管标记不完整: ${fstab_file}"
    exit 1
}
IFS=' ' read -r fstab_state manual_type manual_options <<< "${fstab_result}"
if [ "${fstab_state}" = conflict ]; then
    log_error "${fstab_file} 对 ${KF_NFS_WORKER_MOUNT_PATH} 已有冲突或重复的非受管条目，预期: ${expected_source} (NFS)"
    exit 1
fi

if [ "${mount_status}" -eq 0 ]; then
    log_info "NFS 已挂载，跳过重复挂载: ${expected_source}"
else
    if [ -L "${KF_NFS_WORKER_MOUNT_PATH}" ]; then
        log_error "NFS 挂载目录不能是符号链接: ${KF_NFS_WORKER_MOUNT_PATH}"
        exit 1
    fi
    mkdir -p -- "${KF_NFS_WORKER_MOUNT_PATH}"
    existing_entry=$(find "${KF_NFS_WORKER_MOUNT_PATH}" -mindepth 1 -maxdepth 1 -print -quit)
    if [ -n "${existing_entry}" ]; then
        log_error "NFS 挂载目录非空: ${KF_NFS_WORKER_MOUNT_PATH}"
        exit 1
    fi
    mount_options=()
    if [ -n "${manual_options}" ]; then
        mount_options=(-o "${manual_options}")
    fi
    mount -t "${manual_type:-nfs}" "${mount_options[@]}" "${expected_source}" "${KF_NFS_WORKER_MOUNT_PATH}" || {
        log_error "NFS 挂载失败: ${expected_source} -> ${KF_NFS_WORKER_MOUNT_PATH}"
        exit 1
    }
    mounted=$(findmnt -rn -o SOURCE,FSTYPE --mountpoint "${KF_NFS_WORKER_MOUNT_PATH}") || mounted=''
    if [ "${mounted}" != "${expected_source} nfs" ] && [ "${mounted}" != "${expected_source} nfs4" ]; then
        log_error "NFS 挂载后校验失败: ${KF_NFS_WORKER_MOUNT_PATH}，实际: ${mounted:-未挂载}，预期: ${expected_source} (NFS)"
        exit 1
    fi
fi

if [ "${fstab_state}" = needs-entry ] || [ "${fstab_state}" = remove-managed ]; then
    fstab_content=$(mktemp)
    trap 'rm -f "${fstab_content}"' EXIT
    if [ "${fstab_state}" = needs-entry ]; then
        printf '%s %s nfs defaults,_netdev 0 0\n' "${expected_source}" "${KF_NFS_WORKER_MOUNT_PATH}" > "${fstab_content}"
    fi
    kf_replace_managed_block "${fstab_file}" "${managed_marker_begin}" \
        "${managed_marker_end}" "${fstab_content}" || {
        log_error "NFS 挂载已就绪，但持久化配置写入失败: ${fstab_file}"
        exit 1
    }
fi
log_success "当前 Worker 的 NFS 挂载已幂等完成"
