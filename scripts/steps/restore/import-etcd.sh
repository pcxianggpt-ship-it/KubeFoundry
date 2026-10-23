#!/bin/bash

#===============================================================================
# 脚本名称：import-etcd.sh
# 功能：在隔离容器检查导入快照，或原子登记到固定受管备份目录
# 作者：KubeFactory Team
# 版本：1.0.0
#===============================================================================

set -euo pipefail
umask 077
fail() { printf '[ERROR] %s\n' "$*" >&2; exit 1; }
safe_dir() {
    local path="$1" current='' part mode
    local -a parts
    [[ "$path" =~ ^/[A-Za-z0-9._/-]+$ ]] || fail "导入目录不安全"
    IFS=/ read -r -a parts <<< "$path"
    for part in "${parts[@]}"; do
        [ -n "$part" ] || continue
        [[ "$part" != . && "$part" != .. ]] || fail "导入路径越界"
        current="$current/$part"
        [ -d "$current" ] && [ ! -L "$current" ] && [ "$(stat -c %u -- "$current")" = 0 ] \
            || fail "导入目录必须为 root 所有的真实目录"
        mode=$(stat -c %a -- "$current")
        if (( (8#${mode} & 0022) != 0 )); then
            [ "$current" = /tmp ] && (( (8#${mode} & 01000) != 0 )) || fail "导入目录允许其他账号写入"
        fi
    done
}
safe_file() {
    safe_dir "$(dirname -- "$1")"
    [ -f "$1" ] && [ ! -L "$1" ] && [ "$(stat -c %u -- "$1")" = 0 ] || fail "导入文件不安全"
    local mode
    mode=$(stat -c %a -- "$1")
    (( (8#${mode} & 0022) == 0 )) || fail "导入文件允许其他账号写入"
}
[ "$(id -u)" = 0 ] || fail "快照导入必须在 root 上下文运行"
root=${KF_SYSTEM_ROOT:-}
if [ -n "$root" ]; then safe_dir "$root"; [ "$root" != / ] || fail "测试根目录无效"; fi
[[ "${KF_IMPORT_JOB_ID:-}" =~ ^[1-9][0-9]*$ ]] || fail "导入任务 ID 无效"
[[ "${KF_IMPORT_SHA256:-}" =~ ^[a-f0-9]{64}$ ]] || fail "导入摘要无效"
[[ "${KF_IMPORT_TOKEN:-}" =~ ^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$ ]] || fail "导入标识无效"
# 清理必须覆盖两版固定命名；任一版本失败，上层仍保留 cleanup_pending。
if [ "${KF_IMPORT_ACTION:-}" = cleanup ] && [ -z "${KF_IMPORT_CLEANUP_BRAND:-}" ]; then
    for product in kubefactory kubefoundry; do
        KF_IMPORT_CLEANUP_BRAND="$product" bash "$0"
    done
    exit 0
fi
product=${KF_IMPORT_CLEANUP_BRAND:-kubefactory}
case "$product" in kubefactory|kubefoundry) ;; *) fail "清理命名标识无效" ;; esac
[ "$product" = kubefactory ] || [ "${KF_IMPORT_ACTION:-}" = cleanup ] || fail "旧命名仅用于清理"
directory="${root}/var/lib/$product/jobs/$KF_IMPORT_JOB_ID/etcd-restore/tools"
if [ ! -e "$directory" ] && [ ! -L "$directory" ]; then
    [ "${KF_IMPORT_ACTION:-}" = cleanup ] || fail "导入任务目录不存在"
else
    safe_dir "$directory"
    exec 8>"$directory/import.lock"
    flock -n 8 || fail "该导入任务仍在执行，暂不能回收或重复处理"
fi
inspect="$directory/inspect.$KF_IMPORT_TOKEN"
container="$product-etcd-import-$KF_IMPORT_JOB_ID-$KF_IMPORT_TOKEN"
cleanup_inspection() {
    local names owner target
    # 查询失败不能当作容器不存在，否则可能删除仍在使用的数据。
    names=$(timeout 30s nerdctl --namespace k8s.io ps -a --format '{{.Names}}') || return 1
    for target in "$container" "$container-version"; do
      if grep -Fxq -- "$target" <<< "$names"; then
        owner=$(timeout 15s nerdctl --namespace k8s.io container inspect --format "{{ index .Config.Labels \"$product.io/import-id\" }}" "$target") || return 1
        [ "$owner" = "$KF_IMPORT_TOKEN" ] || return 1
        timeout 60s nerdctl --namespace k8s.io rm -f "$target" >/dev/null || return 1
        names=$(timeout 30s nerdctl --namespace k8s.io ps -a --format '{{.Names}}') || return 1
        if grep -Fxq -- "$target" <<< "$names"; then return 1; fi
      fi
    done
    if [ -e "$inspect" ] || [ -L "$inspect" ]; then
        safe_dir "$inspect"
        rm -rf --one-file-system -- "$inspect"
    fi
}
if [ "${KF_IMPORT_ACTION:-}" = cleanup ]; then
    cleanup_inspection || fail "隔离容器清理未完成，保留目录等待重试"
    # root 原子放置的固定暂存及旧实现留在本任务目录的临时副本。
    for temporary in "$directory/snapshot.upload" "$directory"/."$product"-upload.*; do
        [ -e "$temporary" ] || [ -L "$temporary" ] || continue
        if [ "$temporary" != "$directory/snapshot.upload" ]; then
            [[ "${temporary##*.}" =~ ^[A-Za-z0-9]{10}$ ]] || continue
        fi
        safe_file "$temporary"
        [ "$(stat -c %a -- "$temporary")" = 600 ] || fail "敏感上传暂存权限异常，保留等待核查"
        rm -f -- "$temporary"
    done
    login_uid=${KF_SSH_LOGIN_UID:-0}
    [[ "$login_uid" =~ ^(0|[1-9][0-9]{0,9})$ ]] && [ "$login_uid" -le 4294967294 ] || fail "登录 UID 无效"
    transfer="${root}/tmp/$product-etcd-import-$KF_IMPORT_JOB_ID-$KF_IMPORT_TOKEN"
    if [ -e "$transfer" ] || [ -L "$transfer" ]; then
        safe_dir "${root}/tmp"
        [ -d "$transfer" ] && [ ! -L "$transfer" ] \
            && [ "$(stat -c %u -- "$transfer")" = "$login_uid" ] \
            && [ "$(stat -c %a -- "$transfer")" = 700 ] || fail "私有传输目录属主或权限异常"
        if [ -e "$transfer/payload" ] || [ -L "$transfer/payload" ]; then
            [ -f "$transfer/payload" ] && [ ! -L "$transfer/payload" ] \
                && [ "$(stat -c %u -- "$transfer/payload")" = "$login_uid" ] \
                && [ "$(stat -c %a -- "$transfer/payload")" = 600 ] || fail "私有传输副本属主或权限异常"
            rm -f -- "$transfer/payload"
        fi
        rmdir -- "$transfer" || fail "私有传输目录含未知文件，保留等待核查"
    fi
    if [ -e "$directory/snapshot.db" ] || [ -L "$directory/snapshot.db" ]; then
        safe_file "$directory/snapshot.db"
        rm -f -- "$directory/snapshot.db"
    fi
    backup="${root}/var/backups/$product/etcd"
    if [ -d "$backup" ]; then
        safe_dir "$backup"
        for temporary in "$backup/.$product-import-$KF_IMPORT_JOB_ID."*; do
            [ -e "$temporary" ] || [ -L "$temporary" ] || continue
            safe_dir "$temporary"
            rm -rf --one-file-system -- "$temporary"
        done
    fi
    exit 0
fi
export PATH="$directory:$PATH"
snapshot="$directory/snapshot.db"
safe_file "$directory/yq"
safe_file "$directory/etcdutl"
safe_file "$snapshot"
[ "$(stat -c %a -- "$snapshot")" = 600 ] || fail "快照文件权限必须为 0600"
actual=$(sha256sum -- "$snapshot")
[ "${actual%% *}" = "$KF_IMPORT_SHA256" ] || fail "远端快照摘要不一致"
status=$(timeout 3m "$directory/etcdutl" --write-out=json snapshot status "$snapshot")
revision=$(yq -p=json -r '.revision' <<< "$status")
[[ "$revision" =~ ^[1-9][0-9]{0,17}$ ]] || fail "快照 revision 无效"
safe_file "${root}/etc/kubernetes/manifests/etcd.yaml"
image=$(yq -r '.spec.containers[] | select(.name == "etcd") | .image' "${root}/etc/kubernetes/manifests/etcd.yaml")
[[ "$image" =~ ^[A-Za-z0-9][A-Za-z0-9._:/@-]+$ ]] || fail "etcd 镜像无效"
server=$(timeout 60s nerdctl --namespace k8s.io run --rm --name "$container-version" --label "kubefactory.io/import-id=$KF_IMPORT_TOKEN" --pull=never --net=none --read-only --cap-drop ALL \
    --entrypoint /usr/local/bin/etcd "$image" --version | sed -n 's/^etcd Version: //p')
tool=$(timeout 15s "$directory/etcdutl" version | sed -n 's/^etcdutl version: //p')
[[ "$server" =~ ^3\.5\.[0-9]+$ ]] && [ "$server" = "$tool" ] || fail "导入工具必须与当前 etcd 3.5 完全同版本"
available=$(df -Pk -- "$directory" | awk 'NR==2 {print $4}')
bytes=$(stat -c %s -- "$snapshot")
[[ "$available" =~ ^[0-9]+$ ]] && (( available * 1024 >= bytes * 4 + 134217728 )) || fail "导入隔离检查空间不足"

if [ "${KF_IMPORT_ACTION:-}" = inspect ]; then
    safe_file "${root}/etc/kubernetes/pki/ca.crt"
    # 同一任务只使用一个可核对的目录；重启回收也使用同一标识。
    [ ! -e "$inspect" ] && [ ! -L "$inspect" ] || fail "隔离目录已存在，请先回收原任务"
    mkdir -m 0700 -- "$inspect"
    cleanup() {
        local result=$?
        trap - EXIT
        # 只有本次创建的容器才可删除；数据目录固定在本任务私有目录内。
        cleanup_inspection || { printf '[ERROR] 隔离检查清理未完成，私有数据保留等待回收\n' >&2; result=1; }
        exit "$result"
    }
    trap cleanup EXIT
    trap 'exit 143' TERM HUP
    trap 'exit 130' INT
    if nerdctl --namespace k8s.io container inspect "$container" >/dev/null 2>&1; then fail "同号导入检查容器已存在，请核查原任务"; fi
    timeout 10m "$directory/etcdutl" snapshot restore "$snapshot" --data-dir="$inspect/data" \
        --name=kf-import --initial-cluster=kf-import=http://127.0.0.1:12380 \
        --initial-advertise-peer-urls=http://127.0.0.1:12380 > "$inspect/restore.log" 2>&1
    # 不挂载原 etcd 目录，不开放主机端口，不连接业务网络。
    timeout 60s nerdctl --namespace k8s.io run -d --pull=never --net=none --read-only --cap-drop ALL --user=0:0 \
        --memory=512m --pids-limit=128 --label "kubefactory.io/import-id=$KF_IMPORT_TOKEN" --name "$container" -v "$inspect/data:/restore:rw" \
        --entrypoint /usr/local/bin/etcd "$image" --data-dir=/restore --name=kf-import \
        --listen-client-urls=http://127.0.0.1:12379 --advertise-client-urls=http://127.0.0.1:12379 \
        --listen-peer-urls=http://127.0.0.1:12380 --initial-advertise-peer-urls=http://127.0.0.1:12380 \
        --initial-cluster=kf-import=http://127.0.0.1:12380 >/dev/null
    ready=0
    for attempt in {1..30}; do
        if timeout 10s nerdctl --namespace k8s.io exec "$container" /usr/local/bin/etcdctl \
            --endpoints=http://127.0.0.1:12379 --command-timeout=5s endpoint health >/dev/null 2>&1; then ready=1; break; fi
        sleep 1
    done
    [ "$ready" = 1 ] || fail "隔离快照未能正常打开，原控制面未改动"
    printf '__KF_CLUSTER_INFO__'
    timeout 30s nerdctl --namespace k8s.io exec "$container" /usr/local/bin/etcdctl \
        --endpoints=http://127.0.0.1:12379 --command-timeout=20s --write-out=json get /registry/configmaps/kube-public/cluster-info
    printf '__KF_KUBEADM__'
    timeout 30s nerdctl --namespace k8s.io exec "$container" /usr/local/bin/etcdctl \
        --endpoints=http://127.0.0.1:12379 --command-timeout=20s --write-out=json get /registry/configmaps/kube-system/kubeadm-config
    printf '__KF_NODES__'
    timeout 30s nerdctl --namespace k8s.io exec "$container" /usr/local/bin/etcdctl \
        --endpoints=http://127.0.0.1:12379 --command-timeout=20s --write-out=json get --prefix /registry/minions/
    printf '__KF_CA__'; base64 -w0 "${root}/etc/kubernetes/pki/ca.crt"; printf '\n'
    printf '__KF_REVISION__%s\n' "$revision"
elif [ "${KF_IMPORT_ACTION:-}" = register ]; then
    backup="${root}/var/backups/kubefactory/etcd"
    # 旧集群仅升级管理端时，新目录尚不存在；逐级安全创建，不改旧快照。
    safe_dir "${root}/var/backups"
    for parent in "${root}/var/backups/kubefactory" "$backup"; do
        if [ ! -e "$parent" ] && [ ! -L "$parent" ]; then mkdir -m 0700 -- "$parent"; fi
        safe_dir "$parent"
    done
    safe_dir "$backup"
    [ "$(stat -c %a -- "$backup")" = 700 ] || fail "备份目录权限必须为 0700"
    safe_dir "${root}/run"
    # 兼容旧版定时器使用的同一把互斥锁。
    exec 9>"${root}/run/kubefoundry-etcd-backup.lock"
    flock -n 9 || fail "备份或恢复正在运行，请稍后重试导入"
    available=$(df -Pk -- "$backup" | awk 'NR==2 {print $4}')
    [[ "$available" =~ ^[0-9]+$ ]] && (( available * 1024 >= bytes + 16777216 )) || fail "受管备份磁盘空间不足"
    # 管理端先保存登记意图，再发布文件；断连后仍能识别导入来源。
    id=${KF_IMPORT_BACKUP_ID:-}
    [[ "$id" =~ ^kubefactory-etcd-[0-9]{8}T[0-9]{6}Z\.db$ ]] || fail "登记标识无效"
    for target in "$backup/$id" "$backup/$id.sha256" "$backup/$id.status.json"; do
        [ ! -e "$target" ] && [ ! -L "$target" ] || fail "登记标识已经存在，禁止覆盖"
    done
    temporary=$(mktemp -d -- "$backup/.kubefactory-import-$KF_IMPORT_JOB_ID.XXXXXXXXXX")
    published=0
    sha_created=0
    status_created=0
    cleanup() {
        local result=$?
        trap - EXIT
        if [ "$published" = 0 ]; then
            if [ "$sha_created" = 1 ]; then rm -f -- "$backup/$id.sha256"; fi
            if [ "$status_created" = 1 ]; then rm -f -- "$backup/$id.status.json"; fi
        fi
        if [ -d "$temporary" ] && [ ! -L "$temporary" ] && [[ "$temporary" = "$backup/.kubefactory-import-$KF_IMPORT_JOB_ID."* ]]; then
            rm -rf --one-file-system -- "$temporary"
        fi
        exit "$result"
    }
    trap cleanup EXIT
    trap 'exit 143' TERM HUP
    trap 'exit 130' INT
    install -m 0600 -- "$snapshot" "$temporary/snapshot.db"
    copied=$(sha256sum -- "$temporary/snapshot.db")
    [ "${copied%% *}" = "$KF_IMPORT_SHA256" ] || fail "登记前快照摘要发生变化"
    printf '%s  %s\n' "$KF_IMPORT_SHA256" "$id" > "$temporary/sha256"
    printf '%s\n' "$status" > "$temporary/status.json"
    chmod 0600 "$temporary/sha256" "$temporary/status.json"
    ln -- "$temporary/sha256" "$backup/$id.sha256"
    sha_created=1
    ln -- "$temporary/status.json" "$backup/$id.status.json"
    status_created=1
    ln -- "$temporary/snapshot.db" "$backup/$id"
    published=1
    printf '__KF_BACKUP_ID__%s\n' "$id"
else
    fail "未知导入动作"
fi
