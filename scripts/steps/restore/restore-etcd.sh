#!/bin/bash

#===============================================================================
# 脚本名称：restore-etcd.sh
# 功能：仅对原单控制节点执行同版本受管 etcd 快照恢复
# 作者：KubeFactory Team
# 版本：1.0.0
#===============================================================================

set -euo pipefail
umask 077

fail() { printf '[ERROR] %s\n' "$*" >&2; exit 1; }
phase() { printf '[INFO] ETCD_RESTORE_PHASE=%s\n' "$1"; }
safe_dir() {
    local path="$1" policy="${2:-root}" current='' part mode owner logical allow_login=0
    local -a parts
    [[ "$path" =~ ^/[A-Za-z0-9._/-]+$ ]] || fail "目录路径不安全"
    if [ "$policy" = work ] && [ -n "$work_root" ] && [[ "$path/" = "$work_root/"* ]]; then
        allow_login=1
    fi
    IFS=/ read -r -a parts <<< "$path"
    for part in "${parts[@]}"; do
        [ -n "$part" ] || continue
        [[ "$part" != . && "$part" != .. ]] || fail "目录含越界片段"
        current="${current}/${part}"
        [ -d "$current" ] && [ ! -L "$current" ] || fail "目录不存在或包含符号链接: $current"
        owner=$(stat -c %u -- "$current")
        if [ "$owner" != 0 ]; then
            # 仅放行原工作目录及其父链；数据目录、暂存目录及其子目录仍必须属于 root。
            [ "$allow_login" = 1 ] && [ "$owner" = "$login_uid" ] \
                && [[ "$work_root/" = "$current/"* ]] \
                || fail "目录必须属于 root 或原工作目录的已验证登录账号: $current"
            logical=${current#"${root:-}"}
            case "$logical" in
                /etc|/etc/*|/usr|/usr/*|/var|/var/*|/root|/root/*|/bin|/bin/*|/sbin|/sbin/*|/lib|/lib/*|/lib64|/lib64/*|/boot|/boot/*)
                    fail "系统目录必须属于 root: $current" ;;
            esac
        fi
        mode=$(stat -c %a -- "$current")
        if (( (8#${mode} & 0022) != 0 )); then
            [ "$current" = /tmp ] && [ "$owner" = 0 ] && (( (8#${mode} & 01000) != 0 )) \
                || fail "目录允许组或其他账号写入: $current"
        fi
    done
}
safe_file() {
    local path="$1" mode
    safe_dir "$(dirname -- "$path")"
    [ -f "$path" ] && [ ! -L "$path" ] || fail "文件不存在或不是普通文件: $path"
    [ "$(stat -c %u -- "$path")" = 0 ] || fail "文件必须属于 root: $path"
    mode=$(stat -c %a -- "$path")
    (( (8#${mode} & 0022) == 0 )) || fail "文件允许非 root 写入: $path"
}

# 仅供本地隔离测试；生产服务从不传递 KF_SYSTEM_ROOT。
root=${KF_SYSTEM_ROOT:-}
if [ -n "$root" ]; then
    safe_dir "$root"
    [ "$root" != / ] || fail "测试根目录不能是 /"
    root=${root%/}
fi
backup_dir="${root}/var/backups/kubefactory/etcd"
backup_dirs=("${backup_dir}" "${root}/var/backups/kubefoundry/etcd")
manifests="${root}/etc/kubernetes/manifests"
pki="${root}/etc/kubernetes/pki/etcd"
kubeconfig="${root}/etc/kubernetes/admin.conf"
action=${KF_RESTORE_ACTION:-restore}
[[ "$action" =~ ^(list|preflight|restore|verify)$ ]] || fail "未知恢复操作"
[ "$(id -u)" = 0 ] || fail "etcd 恢复必须在 root 执行上下文运行"
if [ -n "${KF_RESTORE_TOOLS_DIR:-}" ]; then
    safe_dir "$KF_RESTORE_TOOLS_DIR"
    safe_file "$KF_RESTORE_TOOLS_DIR/yq"
    [ -x "$KF_RESTORE_TOOLS_DIR/yq" ] || fail "受管 yq 不可执行"
    export PATH="$KF_RESTORE_TOOLS_DIR:$PATH"
fi
for command in stat sha256sum yq find timeout; do
    command -v "$command" >/dev/null || fail "缺少工具: $command"
done

validate_backup() {
    local id="$1" expected line actual revision
    [[ "$id" =~ ^(kubefactory|kubefoundry)-etcd-[0-9]{8}T[0-9]{6}Z\.db$ ]] || return 1
    for file in "$backup_dir/$id" "$backup_dir/$id.sha256" "$backup_dir/$id.status.json"; do
        (safe_file "$file") >/dev/null 2>&1 || return 1
        [ "$(stat -c %a -- "$file")" = 600 ] || return 1
    done
    [ -s "$backup_dir/$id" ] || return 1
    [ "$(wc -l < "$backup_dir/$id.sha256")" -eq 1 ] || return 1
    line=$(cat -- "$backup_dir/$id.sha256")
    expected=${line%% *}
    [[ "$expected" =~ ^[0-9a-f]{64}$ ]] && [ "$line" = "$expected  $id" ] || return 1
    actual=$(sha256sum -- "$backup_dir/$id")
    [ "${actual%% *}" = "$expected" ] || return 1
    revision=$(yq -p=json -r '.revision' "$backup_dir/$id.status.json") || return 1
    [[ "$revision" =~ ^[1-9][0-9]{0,17}$ ]] || return 1
    printf '%s|%s\n' "$revision" "$expected"
}

if [ "$action" = list ]; then
    declare -A listed=()
    for backup_dir in "${backup_dirs[@]}"; do
        [ -e "$backup_dir" ] || [ -L "$backup_dir" ] || continue
        safe_dir "$backup_dir"
        [ "$(stat -c %a "$backup_dir")" = 700 ] || fail "备份目录权限必须为 0700"
        while IFS= read -r -d '' file; do
            id=${file##*/}
            [[ "$id" =~ ^(kubefactory|kubefoundry)-etcd-[0-9]{8}T[0-9]{6}Z\.db$ ]] || continue
            [ -z "${listed[$id]:-}" ] || fail "新旧备份目录存在同名快照，请先核对: $id"
            listed[$id]=1
            if details=$(validate_backup "$id"); then
                printf '__KF_BACKUP__%s|%s|%s|verified\n' "$id" "$(stat -c %s "$file")" "$details"
            else
                printf '__KF_BACKUP__%s|0|0||invalid\n' "$id"
            fi
        done < <(find "$backup_dir" -maxdepth 1 -type f \( -name 'kubefactory-etcd-*.db' -o -name 'kubefoundry-etcd-*.db' \) -print0 | sort -zr)
    done
    exit 0
fi

# 按已校验的快照标识定位目录；旧备份保留原处，禁止猜测同名副本。
[[ "${KF_RESTORE_BACKUP_ID:-}" =~ ^(kubefactory|kubefoundry)-etcd-[0-9]{8}T[0-9]{6}Z\.db$ ]] || fail "备份标识无效"
located=""
for directory in "${backup_dirs[@]}"; do
    if [ -e "$directory/$KF_RESTORE_BACKUP_ID" ] || [ -L "$directory/$KF_RESTORE_BACKUP_ID" ]; then
        [ -z "$located" ] || fail "新旧备份目录存在同名快照，请先核对"
        located="$directory"
    fi
done
[ -z "$located" ] || backup_dir="$located"

phase preflight
# UID 由 SSH 会话在提权前验证并注入，不根据 sudo 后的 UID 或目录属主推断。
login_uid=${KF_SSH_LOGIN_UID:-0}
[[ "$login_uid" =~ ^(0|[1-9][0-9]{0,9})$ ]] && [ "$login_uid" -le 4294967294 ] \
    || fail "已验证登录 UID 无效"
work_root=${KF_RESTORE_WORK_DIR:-}
if [ -n "$work_root" ]; then
    [[ "$work_root" =~ ^/[A-Za-z0-9._/-]+$ ]] && [ "$work_root" != / ] \
        || fail "原安装工作目录无效"
    safe_dir "$work_root" work
    [ "$(realpath -e -- "$work_root")" = "$work_root" ] || fail "原安装工作目录含重定向"
fi
safe_dir "$backup_dir"
[ "$(stat -c %a "$backup_dir")" = 700 ] || fail "备份目录权限必须为 0700"
[[ "${KF_RESTORE_JOB_ID:-}" =~ ^[1-9][0-9]*$ ]] || fail "缺少受管恢复任务 ID"
[[ "${KF_RESTORE_K8S_VERSION:-}" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || fail "Kubernetes 版本格式无效"
[[ "${KF_RESTORE_HOSTNAME:-}" =~ ^[a-z0-9]([-a-z0-9.]*[a-z0-9])?$ ]] || fail "控制节点名称无效"
[ "$(hostname)" = "$KF_RESTORE_HOSTNAME" ] || fail "主机名与原控制节点不一致"
[[ "${KF_RESTORE_NODE_NAMES:-}" =~ ^[a-z0-9.,-]+$ ]] || fail "节点拓扑无效"
[[ "${KF_RESTORE_SHA256:-}" =~ ^[0-9a-f]{64}$ ]] || fail "快照摘要无效"
details=$(validate_backup "${KF_RESTORE_BACKUP_ID:-}") || fail "受管快照或完整性附件无效"
[ "${details#*|}" = "$KF_RESTORE_SHA256" ] || fail "快照在选择后发生变化"
revision=${details%%|*}
for command in nerdctl crictl kubectl kubelet systemctl openssl flock mktemp realpath mountpoint df; do
    command -v "$command" >/dev/null || fail "缺少恢复工具: $command"
done
[ "$(kubelet --version)" = "Kubernetes v${KF_RESTORE_K8S_VERSION}" ] || fail "本机 Kubernetes 软件版本与原安装版本不一致"
systemctl is-active --quiet containerd || fail "containerd 未运行"
systemctl is-active --quiet kubelet || fail "kubelet 未运行"
# 只暂停固定受管清单目录，必须先证明运行中的 kubelet 确实使用它。
kubelet_pid=$(timeout 15s systemctl show -p MainPID --value kubelet)
[[ "$kubelet_pid" =~ ^[1-9][0-9]*$ ]] || fail "无法确认活动 kubelet 进程"
safe_file "${root}/proc/$kubelet_pid/cmdline"
kubelet_config=''
expect_config=0
while IFS= read -r -d '' argument; do
    if [ "$expect_config" = 1 ]; then
        kubelet_config="$argument"
        expect_config=0
        continue
    fi
    case "$argument" in
        --config=*)
            [ -z "$kubelet_config" ] || fail "kubelet 有重复配置参数"
            kubelet_config=${argument#*=}
            ;;
        --config)
            [ -z "$kubelet_config" ] || fail "kubelet 有重复配置参数"
            expect_config=1
            ;;
        --pod-manifest-path|--pod-manifest-path=*|--manifest-url|--manifest-url=*|--config-dir|--config-dir=*)
            fail "kubelet 使用了静态清单或配置目录覆盖参数，禁止受管恢复"
            ;;
    esac
done < "${root}/proc/$kubelet_pid/cmdline"
[ "$expect_config" = 0 ] && [ "$kubelet_config" = /var/lib/kubelet/config.yaml ] \
    || fail "活动 kubelet 未使用受管配置文件"
safe_file "${root}$kubelet_config"
[ "$(yq -r '.staticPodPath' "${root}$kubelet_config")" = /etc/kubernetes/manifests ] \
    || fail "kubelet 静态清单目录与受管目录不一致"
[ "$(yq -r '.staticPodURL // ""' "${root}$kubelet_config")" = '' ] \
    || fail "禁止通过远程 URL 加载静态 Pod 的节点执行恢复"
safe_file "$kubeconfig"
for cert in ca.crt server.crt peer.crt healthcheck-client.crt; do
    safe_file "$pki/$cert"
    openssl x509 -in "$pki/$cert" -noout -checkend 0 >/dev/null || fail "etcd 证书无效或已过期"
done
for cert in server peer healthcheck-client; do
    safe_file "$pki/$cert.key"
    openssl verify -CAfile "$pki/ca.crt" "$pki/$cert.crt" >/dev/null || fail "etcd 证书链验证失败"
    certificate_key=$(openssl x509 -in "$pki/$cert.crt" -pubkey -noout | openssl pkey -pubin -outform DER | sha256sum)
    private_key=$(openssl pkey -in "$pki/$cert.key" -passin pass: -pubout -outform DER | sha256sum)
    [ "$certificate_key" = "$private_key" ] || fail "etcd 证书与私钥不匹配"
done
safe_dir "$manifests"
for component in etcd kube-apiserver kube-controller-manager kube-scheduler; do
    safe_file "$manifests/$component.yaml"
done
manifest="$manifests/etcd.yaml"
image=$(yq -r '.spec.containers[] | select(.name == "etcd") | .image' "$manifest")
[[ "$image" =~ ^[A-Za-z0-9][A-Za-z0-9._:/@-]+$ ]] || fail "etcd 镜像引用无效"
nerdctl --namespace k8s.io image inspect "$image" >/dev/null || fail "本机缺少当前 etcd 镜像；禁止联网拉取或切换版本"
mapfile -t arguments < <(yq -r '.spec.containers[] | select(.name == "etcd") | .command[]' "$manifest")
member='' cluster='' peer='' container_data=''
for argument in "${arguments[@]}"; do
    case "$argument" in
        --name=*) member=${argument#*=} ;;
        --initial-cluster=*) cluster=${argument#*=} ;;
        --initial-advertise-peer-urls=*) peer=${argument#*=} ;;
        --data-dir=*) container_data=${argument#*=} ;;
        --discovery*|--initial-cluster-state=existing|--force-new-cluster*) fail "不支持动态发现或已有多成员恢复模式" ;;
    esac
done
[ "$member" = "$KF_RESTORE_HOSTNAME" ] && [ "$cluster" = "$member=$peer" ] \
    && [[ "$peer" =~ ^https://[A-Za-z0-9.:-]+:2380$ ]] || fail "仅支持原单成员本地 etcd 拓扑"
data=$(yq -r '.spec.volumes[] | select(.name == "etcd-data") | .hostPath.path' "$manifest")
mount=$(yq -r '.spec.containers[] | select(.name == "etcd") | .volumeMounts[] | select(.name == "etcd-data") | .mountPath' "$manifest")
[ "$container_data" = "$mount" ] || fail "etcd 数据卷与运行参数不一致"
[ "$data" = "${KF_RESTORE_ETCD_DATA_DIR:-}" ] || fail "etcd 数据目录与原安装快照不一致"
safe_dir "$data" work
[ "$(stat -c %u -- "$data")" = 0 ] || fail "etcd 数据目录必须属于 root: $data"
safe_dir "$(dirname "$data")" work
if mountpoint -q -- "$data"; then fail "etcd 数据目录是挂载点，不能安全原子切换"; fi
[ "$(stat -c %d "$data")" = "$(stat -c %d "$(dirname "$data")")" ] || fail "etcd 数据目录与父目录不在同一文件系统"
available_kb=$(df -Pk "$(dirname "$data")" | awk 'NR==2 {print $4}')
snapshot_bytes=$(stat -c %s "$backup_dir/$KF_RESTORE_BACKUP_ID")
[[ "$available_kb" =~ ^[0-9]+$ ]] && (( available_kb * 1024 >= snapshot_bytes * 2 + 134217728 )) \
    || fail "磁盘空间不足，必须先为新数据目录及保留原数据准备空间"
safe_dir "$backup_dir"
[ "$(realpath -e "$data")" = "$data" ] || fail "数据目录含重定向"
for component in kube-apiserver kube-controller-manager kube-scheduler; do
    component_image=$(yq -r '.spec.containers[0].image' "$manifests/$component.yaml")
    [[ "$component_image" = *":v${KF_RESTORE_K8S_VERSION}" ]] || fail "控制面镜像与原安装版本不一致"
    nerdctl --namespace k8s.io image inspect "$component_image" >/dev/null || fail "本机控制面镜像不完整"
done
api_etcd=''
while IFS= read -r argument; do
    case "$argument" in --etcd-servers=*) api_etcd=${argument#*=} ;; esac
done < <(yq -r '.spec.containers[0].command[]' "$manifests/kube-apiserver.yaml")
[ "$api_etcd" = https://127.0.0.1:2379 ] || fail "仅支持 API Server 使用本机受管 etcd，禁止外部 etcd 恢复"
etcd_version=$(timeout 60s nerdctl --namespace k8s.io run --rm --pull=never --net=none --read-only \
    --cap-drop ALL --entrypoint /usr/local/bin/etcd "$image" --version)
staging=''
host_tool=${KF_RESTORE_ETCDUTL:-}
if [ -n "$host_tool" ]; then
    safe_file "$host_tool"
    [ -x "$host_tool" ] || fail "受管 etcdutl 不可执行"
fi
etcd_tool() {
    local limit=5m
    if [ "$1" = version ] || [[ "$*" = *--help ]]; then limit=60s
    elif [[ "$*" = 'snapshot restore '* ]]; then limit=20m
    fi
    if [ -n "$host_tool" ]; then
        timeout "$limit" "$host_tool" "$@"
    else
        local -a mounts=(-v "$backup_dir:/snapshots:ro")
        [ -z "$staging" ] || mounts+=(-v "$staging:/restore:rw")
        timeout "$limit" nerdctl --namespace k8s.io run --rm --pull=never --net=none --read-only \
            --cap-drop ALL "${mounts[@]}" --entrypoint /usr/local/bin/etcdutl "$image" "$@"
    fi
}
snapshot_input="/snapshots/$KF_RESTORE_BACKUP_ID"
[ -z "$host_tool" ] || snapshot_input="$backup_dir/$KF_RESTORE_BACKUP_ID"
tool_version=$(etcd_tool version)
server_version=$(sed -n 's/^etcd Version: //p' <<< "$etcd_version")
restore_version=$(sed -n 's/^etcdutl version: //p' <<< "$tool_version")
[[ "$server_version" =~ ^3\.5\.[0-9]+$ ]] && [ "$restore_version" = "$server_version" ] || fail "只支持与当前 etcd 3.5 完全同版本的 etcdutl"
help=$(etcd_tool snapshot restore --help)
[[ "$help" = *--bump-revision* && "$help" = *--mark-compacted* ]] || fail "当前 etcdutl 不支持 Kubernetes 安全恢复所需的 revision bump/compaction"
snapshot_status=$(etcd_tool --write-out=json snapshot status "$snapshot_input")
[ "$(yq -p=json -r '.revision' <<< "$snapshot_status")" = "$revision" ] || fail "快照内部 revision 与状态附件不符"

if [ "$action" = preflight ]; then phase preflight_passed; exit 0; fi

etcd_health() {
    timeout 30s nerdctl --namespace k8s.io run --rm --pull=never --net=host --read-only \
        --cap-drop ALL -v "$pki:/certs:ro" --entrypoint /usr/local/bin/etcdctl "$image" \
        --endpoints=https://127.0.0.1:2379 --cacert=/certs/ca.crt \
        --cert=/certs/healthcheck-client.crt --key=/certs/healthcheck-client.key endpoint health
}
verify_cluster() {
    local names expected_name observed
    etcd_health || { printf '[ERROR] 新 etcd 健康检查失败\n' >&2; return 1; }
    KUBECONFIG="$kubeconfig" timeout 30s kubectl get --raw=/readyz >/dev/null \
        || { printf '[ERROR] Kubernetes API 尚未就绪\n' >&2; return 1; }
    names=$(KUBECONFIG="$kubeconfig" timeout 30s kubectl get nodes \
        -o 'jsonpath={range .items[*]}{.metadata.name}{"\n"}{end}') || return 1
    observed=$(printf '%s\n' "$names" | sed '/^$/d' | sort | paste -sd,)
    expected_name=$(tr ',' '\n' <<< "$KF_RESTORE_NODE_NAMES" | sort | paste -sd,)
    [ "$observed" = "$expected_name" ] \
        || { printf '[ERROR] 恢复后的节点清单与原拓扑不符\n' >&2; return 1; }
    KUBECONFIG="$kubeconfig" timeout 30s kubectl wait --for=condition=Ready nodes --all --timeout=15s >/dev/null \
        || { printf '[ERROR] API 已就绪，但原拓扑中仍有节点未 Ready\n' >&2; return 1; }
}
if [ "$action" = verify ]; then
    verify_cluster || fail "恢复后的 etcd、API 或节点就绪检查未通过"
    phase verified
    exit 0
fi

safe_dir "${root}/run"
# 与旧版定时备份共用锁，避免改名升级期间并行备份与恢复。
exec 9>"${root}/run/kubefoundry-etcd-backup.lock"
flock -n 9 || fail "etcd 备份或恢复任务正在运行"
evidence_parent="${root}/var/backups/kubefactory/restore"
[ -e "$evidence_parent" ] || install -d -m 0700 "$evidence_parent"
safe_dir "$evidence_parent"
evidence="$evidence_parent/job-$KF_RESTORE_JOB_ID"
[ ! -e "$evidence" ] && [ ! -L "$evidence" ] || fail "恢复任务已有诊断目录；禁止自动重入"
mkdir -m 0700 "$evidence"
mkdir -m 0700 "$evidence/manifests"
staging=$(mktemp -d -- "$(dirname "$data")/.kubefactory-etcd-restore.${KF_RESTORE_JOB_ID}.XXXXXXXXXX")
safe_dir "$staging" work
old="${data}.before-restore-${KF_RESTORE_JOB_ID}"
[ ! -e "$old" ] && [ ! -L "$old" ] || fail "原数据保留目录已存在"
paused=0
api_exposed=0
active_timers=()
for timer in kubefactory-etcd-backup.timer kubefoundry-etcd-backup.timer; do
    if systemctl is-active --quiet "$timer"; then active_timers+=("$timer"); fi
done

finish() {
    local result=$? component recovery_failed=0 quiesce_failed=0
    trap - EXIT
    trap '' INT TERM HUP
    set +e
    if [ "$result" -ne 0 ]; then
        printf '[ERROR] 恢复失败；诊断目录=%s，当前数据=%s，原数据保留路径=%s\n' "$evidence" "$data" "$old" >&2
        timeout 15s crictl ps -a > "$evidence/containers.txt" 2>&1 || :
        timeout 15s journalctl -u kubelet -n 80 --no-pager > "$evidence/kubelet.txt" 2>&1 || :
        if [ "$paused" = 1 ]; then
            # 先停运行时容器再回切，绝不让 etcd 打开正在搬运的数据。
            timeout 90s systemctl stop kubelet || quiesce_failed=1
            state=$(timeout 15s systemctl show -p ActiveState --value kubelet) || quiesce_failed=1
            [ "$state" = inactive ] || quiesce_failed=1
            for component in etcd kube-apiserver kube-controller-manager kube-scheduler; do
                [ ! -f "$manifests/$component.yaml" ] \
                    || mv -T -- "$manifests/$component.yaml" "$evidence/manifests/$component.yaml" \
                    || quiesce_failed=1
            done
            for component in etcd kube-apiserver kube-controller-manager kube-scheduler; do
                ids=$(timeout 30s crictl ps -q --name "^${component}$") || quiesce_failed=1
                while IFS= read -r id; do
                    [ -z "$id" ] && continue
                    [[ "$id" =~ ^[a-f0-9]{12,64}$ ]] || { quiesce_failed=1; continue; }
                    timeout 45s crictl stop "$id" >/dev/null 2>&1 || quiesce_failed=1
                done <<< "$ids"
            done
            remaining=$(timeout 30s crictl ps -o json | yq -p=json -r '[.containers[] | select(.metadata.name == "etcd" or .metadata.name == "kube-apiserver" or .metadata.name == "kube-controller-manager" or .metadata.name == "kube-scheduler")] | length') || quiesce_failed=1
            [ "$remaining" = 0 ] || quiesce_failed=1
            if [ "$quiesce_failed" = 1 ]; then
                recovery_failed=1
                printf '[ERROR] 控制面未能确认完全停止；禁止切换任何数据，请立即核查 kubelet、容器与暂停清单\n' >&2
            fi
            if [ "$api_exposed" = 1 ]; then
                # 客户端可能已看到 bump 后的 revision，自动启用旧目录会造成 revision 倒退。
                recovery_failed=1
                printf '[ERROR] API 已开放后发生失败；禁止自动回切旧 revision。请核查控制面暂停状态并人工处理。当前数据=%s，原数据=%s，暂停清单=%s\n' \
                    "$data" "$old" "$evidence/manifests" >&2
            fi
            if [ -d "$old" ] && [ -d "$data" ] && [ "$recovery_failed" = 0 ]; then
                mv -T -- "$data" "$staging/failed-data" || recovery_failed=1
            fi
            if [ -d "$old" ] && [ ! -e "$data" ] && [ "$recovery_failed" = 0 ]; then
                mv -T -- "$old" "$data" || recovery_failed=1
            fi
            if [ "$recovery_failed" = 0 ]; then
                for component in etcd kube-apiserver kube-controller-manager kube-scheduler; do
                    [ ! -f "$evidence/manifests/$component.yaml" ] \
                        || mv -T -- "$evidence/manifests/$component.yaml" "$manifests/$component.yaml" \
                        || recovery_failed=1
                done
                timeout 90s systemctl start kubelet || recovery_failed=1
            fi
            if [ "$recovery_failed" = 0 ]; then
                printf 'rolled_back\n' > "$evidence/recovery"
            else
                printf 'manual_required\n' > "$evidence/recovery"
                printf '[ERROR] 原环境自动回切未完成，请根据诊断目录人工处理；清单保持暂停\n' >&2
            fi
        fi
        printf 'failed\n' > "$evidence/result"
    else
        printf 'success\n' > "$evidence/result"
    fi
    if [ "$recovery_failed" = 0 ]; then
        for timer in "${active_timers[@]}"; do timeout 60s systemctl start "$timer" || :; done
    fi
    exit "$result"
}
trap finish EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
trap 'exit 129' HUP

phase restore_new_data
printf '%s\n' "$image" > "$evidence/etcd-image"
printf '%s\n' "$KF_RESTORE_SHA256" > "$evidence/snapshot-sha256"
printf 'original=%s\nretained=%s\nstaging=%s\n' "$data" "$old" "$staging" > "$evidence/data-layout"
cp -- "$backup_dir/$KF_RESTORE_BACKUP_ID.status.json" "$evidence/snapshot-status.json"
for component in etcd kube-apiserver kube-controller-manager kube-scheduler; do
    sha256sum -- "$manifests/$component.yaml"
done > "$evidence/manifests.sha256"
new_data=/restore/new
[ -z "$host_tool" ] || new_data="$staging/new"
etcd_tool snapshot restore "$snapshot_input" \
    --data-dir="$new_data" --name="$member" --initial-cluster="$cluster" \
    --initial-advertise-peer-urls="$peer" --initial-cluster-token="kubefactory-restore-${KF_RESTORE_JOB_ID}" \
    --bump-revision=1000000000000 --mark-compacted > "$evidence/restore.txt" 2>&1
safe_dir "$staging/new/member" work
[ -s "$staging/new/member/snap/db" ] || fail "新 etcd 数据目录未完整生成；原数据未改动"
# 暂停前最后一次核对被固定的快照和静态清单。
[ "$(validate_backup "$KF_RESTORE_BACKUP_ID")" = "$details" ] || fail "恢复准备期间备份发生变化"
sha256sum --check --strict "$evidence/manifests.sha256" >/dev/null || fail "恢复准备期间静态清单发生变化"
for timer in "${active_timers[@]}"; do timeout 60s systemctl stop "$timer"; done
phase pause_static_pods
paused=1
timeout 90s systemctl stop kubelet
[ "$(timeout 15s systemctl show -p ActiveState --value kubelet)" = inactive ] || fail "kubelet 未停止，禁止切换数据"
for component in kube-apiserver kube-controller-manager kube-scheduler etcd; do
    mv -T -- "$manifests/$component.yaml" "$evidence/manifests/$component.yaml"
done
for component in kube-apiserver kube-controller-manager kube-scheduler etcd; do
    ids=$(timeout 30s crictl ps -q --name "^${component}$") || fail "无法查询静态控制面容器"
    while IFS= read -r id; do
        [ -z "$id" ] && continue
        [[ "$id" =~ ^[a-f0-9]{12,64}$ ]] || fail "运行时容器 ID 无效"
        timeout 45s crictl stop "$id" >/dev/null
    done <<< "$ids"
done
running=$(timeout 30s crictl ps -o json | yq -p=json -r '[.containers[] | select(.metadata.name == "etcd" or .metadata.name == "kube-apiserver" or .metadata.name == "kube-controller-manager" or .metadata.name == "kube-scheduler")] | length')
[ "$running" = 0 ] || fail "静态控制面容器未全部停止，禁止切换数据"
phase switch_data
mv -T -- "$data" "$old"
mv -T -- "$staging/new" "$data"
phase start_etcd
cp -p -- "$evidence/manifests/etcd.yaml" "$evidence/etcd.yaml"
mv -T -- "$evidence/manifests/etcd.yaml" "$manifests/etcd.yaml"
timeout 90s systemctl start kubelet
ready=0
deadline=$((SECONDS + 180))
while [ "$SECONDS" -lt "$deadline" ]; do
    if etcd_health > "$evidence/etcd-health.txt" 2>&1; then ready=1; break; fi
    sleep 5
done
[ "$ready" = 1 ] || fail "新 etcd 健康检查失败，API 尚未开放，将尝试回切原数据"
phase start_control_plane
# 在 API 清单重新交给 kubelet 之前固定安全边界，之后失败只能暂停并保留两套数据。
api_exposed=1
for component in kube-apiserver kube-controller-manager kube-scheduler; do
    # 保留诊断副本；清单原子回到 kubelet 目录。
    cp -p -- "$evidence/manifests/$component.yaml" "$evidence/$component.yaml"
    mv -T -- "$evidence/manifests/$component.yaml" "$manifests/$component.yaml"
done
phase verify
ready=0
deadline=$((SECONDS + 600))
while [ "$SECONDS" -lt "$deadline" ]; do
    if verify_cluster > "$evidence/health.txt" 2>&1; then ready=1; break; fi
    sleep 10
done
[ "$ready" = 1 ] || fail "API 开放后原拓扑节点健康检查失败；将暂停控制面并保留数据，禁止自动回切旧 revision"
phase verified
printf '[SUCCESS] 同版本 etcd 恢复并通过 etcd/API/原拓扑节点就绪检查；原数据保留在 %s\n' "$old"
