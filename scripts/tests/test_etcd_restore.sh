#!/bin/bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
if [ "$(id -u)" != 0 ]; then
    printf 'SKIP: etcd restore fixture requires local root ownership checks\n'
    exit 0
fi
TMP=$(mktemp -d /tmp/kubefactory-restore-test.XXXXXXXXXX)
trap 'result=$?; if [ "$result" -ne 0 ]; then cat "$TMP/result.log" >&2; tail -30 "$KF_TEST_LOG" >&2; fi; rm -rf -- "$TMP"; exit "$result"' EXIT
mkdir "$TMP/bin"
ln -s "$ROOT/tools/yq_linux_amd64" "$TMP/bin/yq"
export PATH="$TMP/bin:$PATH"
export KF_RESTORE_HOSTNAME=cp-a KF_RESTORE_NODE_NAMES=cp-a,worker-a
export KF_RESTORE_K8S_VERSION=1.30.14 KF_RESTORE_BACKUP_ID=kubefactory-etcd-20261016T010203Z.db
export KF_RESTORE_JOB_ID=101 KF_RESTORE_ACTION=restore
export KF_TEST_LOG="$TMP/operations.log"
export KF_TEST_STATE="$TMP/state"

cat > "$TMP/bin/hostname" <<'EOF'
#!/bin/bash
printf 'cp-a\n'
EOF
cat > "$TMP/bin/kubelet" <<'EOF'
#!/bin/bash
printf 'Kubernetes v1.30.14\n'
EOF
cat > "$TMP/bin/systemctl" <<'EOF'
#!/bin/bash
printf 'systemctl %s\n' "$*" >> "$KF_TEST_LOG"
names=(etcd kube-apiserver kube-controller-manager kube-scheduler)
if [ "$1" = show ]; then
    if [[ "$*" = *MainPID* ]]; then printf '4321\n'; else cat "$KF_TEST_STATE/kubelet-state"; fi
    exit 0
fi
if { [ "$1" = start ] || [ "$1" = stop ]; } && [ "$2" = kubelet ]; then
    if [ "$(cat "$KF_TEST_STATE/kubelet-state")" = active ] || [ "$1" = start ]; then
        for name in "${names[@]}"; do
            [ ! -f "$KF_SYSTEM_ROOT/etc/kubernetes/manifests/$name.yaml" ] || touch "$KF_TEST_STATE/$name.running"
        done
    fi
    if [ "$1" = start ] || [ "${KF_TEST_KUBELET_STUCK:-0}" = 1 ]; then state=active; else state=inactive; fi
    printf '%s\n' "$state" > "$KF_TEST_STATE/kubelet-state"
fi
exit 0
EOF
cat > "$TMP/bin/openssl" <<'EOF'
#!/bin/bash
# 证书解析由模拟器固定；实际证书/私钥匹配命令仍完整执行。
if [ "$1" = pkey ]; then cat >/dev/null; fi
printf 'same-public-key\n'
EOF
cat > "$TMP/bin/nerdctl" <<'EOF'
#!/bin/bash
printf 'nerdctl %s\n' "$*" >> "$KF_TEST_LOG"
if [[ "$*" = *'image inspect'* ]] && [ "${KF_TEST_MISSING_IMAGE:-0}" = 1 ]; then exit 1; fi
if [[ "$*" = *'--entrypoint /usr/local/bin/etcd '* ]]; then printf 'etcd Version: 3.5.15\n'; fi
if [[ "$*" = *'--entrypoint /usr/local/bin/etcdutl '* ]]; then
    [[ "$*" = *'--user 0:0 --cap-drop ALL --cap-add DAC_READ_SEARCH'* ]] || exit 1
    while [ "$1" != --entrypoint ]; do shift; done
    shift 3
    exec "$KF_SYSTEM_ROOT/tools/etcdutl" "$@"
fi
if [[ "$*" = *'--entrypoint /usr/local/bin/etcdctl '* ]]; then
    [ "${KF_TEST_ETCD_FAIL:-0}" != 1 ] || exit 1
    if [ "${KF_TEST_ETCD_TERM:-0}" = 1 ]; then kill -TERM "$KF_TEST_RESTORE_PID"; exit 143; fi
fi
exit 0
EOF
cat > "$TMP/bin/crictl" <<'EOF'
#!/bin/bash
printf 'crictl %s\n' "$*" >> "$KF_TEST_LOG"
names=(etcd kube-apiserver kube-controller-manager kube-scheduler)
ids=(eeeeeeeeeeeeeeee aaaaaaaaaaaaaaaa bbbbbbbbbbbbbbbb cccccccccccccccc)
if [[ "$*" = *'-o json'* ]]; then
    printf '{"containers":['
    separator=''
    for index in 0 1 2 3; do
        if [ -f "$KF_TEST_STATE/${names[index]}.running" ]; then
            printf '%s{"metadata":{"name":"%s"}}' "$separator" "${names[index]}"
            separator=,
        fi
    done
    printf ']}\n'
elif [[ "$*" = *'-q --name'* ]]; then
    for index in 0 1 2 3; do
        if [[ "$*" = *"^${names[index]}$"* ]] \
            && [ -f "$KF_TEST_STATE/${names[index]}.running" ]; then printf '%s\n' "${ids[index]}"; fi
    done
elif [ "$1" = stop ]; then
    for index in 0 1 2 3; do
        if [ "$2" = "${ids[index]}" ]; then
            if [ "$index" != 0 ] || [ "${KF_TEST_STILL_RUNNING:-0}" != 1 ]; then
                rm -f "$KF_TEST_STATE/${names[index]}.running"
            fi
        fi
    done
fi
exit 0
EOF
cat > "$TMP/bin/kubectl" <<'EOF'
#!/bin/bash
printf 'kubectl %s\n' "$*" >> "$KF_TEST_LOG"
if [ "${KF_TEST_HEALTH_FAIL:-0}" = 1 ]; then exit 1; fi
if [ "${KF_TEST_API_TERM:-0}" = 1 ]; then kill -TERM "$KF_TEST_RESTORE_PID"; exit 143; fi
if [[ "$*" = *'wait --for=condition=Ready'* ]] && [ "${KF_TEST_NODE_NOT_READY:-0}" = 1 ]; then exit 1; fi
if [[ "$*" = *'get nodes'* ]]; then printf 'cp-a\nworker-a\n'; fi
exit 0
EOF
cat > "$TMP/bin/sleep" <<'EOF'
#!/bin/bash
# 健康失败场景立即触发退出，避免在本地模拟等待生产重试窗口。
exit 1
EOF
cat > "$TMP/bin/journalctl" <<'EOF'
#!/bin/bash
printf 'fixture kubelet diagnostics\n'
EOF
cat > "$TMP/bin/etcdutl" <<'EOF'
#!/bin/bash
printf 'etcdutl %s\n' "$*" >> "$KF_TEST_LOG"
case "$*" in
    version) printf 'etcdutl version: %s\n' "${KF_TEST_TOOL_VERSION:-3.5.15}" ;;
    'snapshot restore --help') printf '%s\n' '--bump-revision --mark-compacted' ;;
    *'snapshot status'*) printf '{"revision":42,"hash":1,"totalSize":100}\n' ;;
    'snapshot restore '*)
        [ "${KF_TEST_RESTORE_FAIL:-0}" != 1 ] || exit 1
        for argument in "$@"; do
            case "$argument" in --data-dir=*) data=${argument#*=} ;; esac
        done
        mkdir -p "$data/member/snap"
        printf 'restored-data\n' > "$data/member/snap/db"
        if [ "${KF_TEST_LOGIN_OWNED_NEW_DATA:-0}" = 1 ]; then chown 1000 "$data"; fi
        ;;
esac
EOF
chmod 0755 "$TMP/bin/"*

fixture() {
    local name="$1" work="${2:-data/k8s}" cert component
    export KF_SYSTEM_ROOT="$TMP/$name"
    export KF_RESTORE_WORK_DIR="$KF_SYSTEM_ROOT/$work"
    export KF_RESTORE_ETCD_DATA_DIR="$KF_RESTORE_WORK_DIR/etcd_root"
    export KF_SSH_LOGIN_UID=0
    export KF_RESTORE_ETCDUTL="$KF_SYSTEM_ROOT/tools/etcdutl"
    rm -rf -- "$KF_TEST_STATE"
    mkdir "$KF_TEST_STATE"
    printf 'active\n' > "$KF_TEST_STATE/kubelet-state"
    for component in etcd kube-apiserver kube-controller-manager kube-scheduler; do
        touch "$KF_TEST_STATE/$component.running"
    done
    mkdir -p "$KF_SYSTEM_ROOT"/{etc/kubernetes/manifests,etc/kubernetes/pki/etcd,var/lib/kubelet,proc/4321,var/backups/kubefactory/etcd,run,tools}
    mkdir -p "$KF_RESTORE_ETCD_DATA_DIR"
    printf '/usr/local/bin/kubelet\0--config=/var/lib/kubelet/config.yaml\0' > "$KF_SYSTEM_ROOT/proc/4321/cmdline"
    printf 'staticPodPath: /etc/kubernetes/manifests\n' > "$KF_SYSTEM_ROOT/var/lib/kubelet/config.yaml"
    chmod 0700 "$KF_SYSTEM_ROOT/var/backups/kubefactory/etcd"
    cp "$TMP/bin/etcdutl" "$KF_RESTORE_ETCDUTL"
    printf 'original-data\n' > "$KF_RESTORE_ETCD_DATA_DIR/original"
    touch "$KF_SYSTEM_ROOT/etc/kubernetes/admin.conf"
    for cert in ca.crt server.crt peer.crt healthcheck-client.crt server.key peer.key healthcheck-client.key; do
        printf 'fixture\n' > "$KF_SYSTEM_ROOT/etc/kubernetes/pki/etcd/$cert"
    done
    for component in kube-apiserver kube-controller-manager kube-scheduler; do
        cat > "$KF_SYSTEM_ROOT/etc/kubernetes/manifests/$component.yaml" <<EOF
spec:
  containers:
    - image: registry:5000/registry.k8s.io/$component:v1.30.14
EOF
    done
    printf '      command:\n        - kube-apiserver\n        - --etcd-servers=https://127.0.0.1:2379\n' \
        >> "$KF_SYSTEM_ROOT/etc/kubernetes/manifests/kube-apiserver.yaml"
    cat > "$KF_SYSTEM_ROOT/etc/kubernetes/manifests/etcd.yaml" <<EOF
spec:
  containers:
    - name: etcd
      image: registry:5000/registry.k8s.io/etcd:3.5.15-0
      command:
        - etcd
        - --name=cp-a
        - --initial-cluster=cp-a=https://10.0.0.1:2380
        - --initial-advertise-peer-urls=https://10.0.0.1:2380
        - --data-dir=/var/lib/etcd
      volumeMounts:
        - name: etcd-data
          mountPath: /var/lib/etcd
  volumes:
    - name: etcd-data
      hostPath:
        path: $KF_RESTORE_ETCD_DATA_DIR
EOF
    local backup="$KF_SYSTEM_ROOT/var/backups/kubefactory/etcd/$KF_RESTORE_BACKUP_ID"
    printf 'fixture-snapshot\n' > "$backup"
    printf '{"revision":42}\n' > "$backup.status.json"
    export KF_RESTORE_SHA256
    KF_RESTORE_SHA256=$(sha256sum "$backup" | awk '{print $1}')
    printf '%s  %s\n' "$KF_RESTORE_SHA256" "$KF_RESTORE_BACKUP_ID" > "$backup.sha256"
    chmod 0600 "$backup" "$backup.status.json" "$backup.sha256"
    : > "$KF_TEST_LOG"
}
restore() {
    bash -c 'export KF_TEST_RESTORE_PID=$$; exec /bin/bash "$1"' _ \
        "$ROOT/scripts/steps/restore/restore-etcd.sh" > "$TMP/result.log" 2>&1
}
unchanged() {
    grep -Fxq original-data "$KF_RESTORE_ETCD_DATA_DIR/original"
    [ -f "$KF_SYSTEM_ROOT/etc/kubernetes/manifests/etcd.yaml" ]
    ! grep -q 'systemctl stop kubelet' "$KF_TEST_LOG"
}

fixture listing
mkdir "$TMP/no-yq-bin"
for command in bash id stat sha256sum find timeout base64 wc cat sort; do
    ln -s "$(command -v "$command")" "$TMP/no-yq-bin/$command"
done
PATH="$TMP/no-yq-bin" KF_RESTORE_ACTION=list KF_RESTORE_TOOLS_DIR=/missing-tools restore
grep -Eq '__KF_BACKUP__.*\|[A-Za-z0-9+/=]+\|[0-9a-f]{64}\|verified' "$TMP/result.log"
cut -d'|' -f3 "$TMP/result.log" | base64 -d | grep -Fq '"revision":42'
[ ! -e "$KF_SYSTEM_ROOT/var/lib/kubefactory/etcd-inspect" ]
printf 'corruption' >> "$KF_SYSTEM_ROOT/var/backups/kubefactory/etcd/$KF_RESTORE_BACKUP_ID"
KF_RESTORE_ACTION=list restore
grep -Fq '|invalid' "$TMP/result.log"
if restore; then exit 1; fi
unchanged

fixture preflight
KF_RESTORE_ACTION=preflight restore
unchanged
if KF_TEST_MISSING_IMAGE=1 restore; then exit 1; fi
unchanged
if KF_TEST_TOOL_VERSION=3.5.16 restore; then exit 1; fi
unchanged
if KF_TEST_RESTORE_FAIL=1 restore; then exit 1; fi
unchanged

# 普通账号持有的备份目录和快照可扫描、预检查及恢复，不修改原权限。
for backup_mode in 0700 0755 0775; do
    fixture "user_owned_backup_$backup_mode"
    user_backup="$KF_SYSTEM_ROOT/var/backups/kubefactory/etcd"
    chown 1001:1001 "$user_backup" "$user_backup/"*
    chmod "$backup_mode" "$user_backup"
    KF_RESTORE_ACTION=list restore
    grep -Eq '__KF_BACKUP__.*\|[A-Za-z0-9+/=]+\|[0-9a-f]{64}\|verified' "$TMP/result.log"
    KF_RESTORE_ACTION=preflight restore
    unchanged
    restore
    [ "$(stat -c '%u:%g' "$user_backup")" = 1001:1001 ]
    [ "$(stat -c %a "$user_backup")" = "${backup_mode#0}" ]
    [ "$(stat -c %u "$user_backup/$KF_RESTORE_BACKUP_ID")" = 1001 ]
    grep -Fxq restored-data "$KF_RESTORE_ETCD_DATA_DIR/member/snap/db"
done

fixture user_owned_backup_container
chown 1001:1001 "$KF_SYSTEM_ROOT/var/backups/kubefactory/etcd" "$KF_SYSTEM_ROOT/var/backups/kubefactory/etcd/"*
(unset KF_RESTORE_ETCDUTL; KF_RESTORE_ACTION=preflight restore)
unchanged
grep -q 'nerdctl .*--cap-add DAC_READ_SEARCH .*snapshot status' "$KF_TEST_LOG"

# 旧名称和目录的快照仍可列出及恢复；同名双副本必须拒绝且不暂停控制面。
fixture legacy_backup
new_backup="$KF_SYSTEM_ROOT/var/backups/kubefactory/etcd"
legacy_backup="$KF_SYSTEM_ROOT/var/backups/kubefoundry/etcd"
mkdir -p "$(dirname "$legacy_backup")"
mv -- "$new_backup" "$legacy_backup"
current_id="$KF_RESTORE_BACKUP_ID"
export KF_RESTORE_BACKUP_ID="${current_id/kubefactory/kubefoundry}"
for suffix in '' .status.json .sha256; do mv -- "$legacy_backup/$current_id$suffix" "$legacy_backup/$KF_RESTORE_BACKUP_ID$suffix"; done
printf '%s  %s\n' "$KF_RESTORE_SHA256" "$KF_RESTORE_BACKUP_ID" > "$legacy_backup/$KF_RESTORE_BACKUP_ID.sha256"
KF_RESTORE_ACTION=list restore
grep -Fq "__KF_BACKUP__$KF_RESTORE_BACKUP_ID|" "$TMP/result.log"
KF_RESTORE_ACTION=preflight restore
unchanged
restore
[ -f "$KF_SYSTEM_ROOT/run/kubefoundry-etcd-backup.lock" ]
fixture legacy_duplicate
mkdir -p "$KF_SYSTEM_ROOT/var/backups/kubefoundry"
cp -a "$KF_SYSTEM_ROOT/var/backups/kubefactory/etcd" "$KF_SYSTEM_ROOT/var/backups/kubefoundry/etcd"
if KF_RESTORE_ACTION=list restore; then exit 1; fi
if restore; then exit 1; fi
unchanged
export KF_RESTORE_BACKUP_ID="$current_id"

for home_mode in 0700 0755 0775 0777; do
    fixture "login_home_$home_mode" home/app1/k8s_install
    chown 1000 "$KF_SYSTEM_ROOT/home/app1"
    chmod "$home_mode" "$KF_SYSTEM_ROOT/home/app1"
    export KF_SSH_LOGIN_UID=1000
    KF_RESTORE_ACTION=preflight restore
    unchanged
    restore
    grep -Fxq restored-data "$KF_RESTORE_ETCD_DATA_DIR/member/snap/db"
    grep -Fxq original-data "${KF_RESTORE_ETCD_DATA_DIR}.before-restore-101/original"
    [ "$(stat -c %u "$KF_RESTORE_ETCD_DATA_DIR")" = 0 ]
    [ "$(stat -c %u "${KF_RESTORE_ETCD_DATA_DIR}.before-restore-101")" = 0 ]
    KF_RESTORE_ACTION=verify restore
    grep -Fq 'ETCD_RESTORE_PHASE=verified' "$TMP/result.log"
done

fixture login_work_root home/app1/k8s_install
chown 1000 "$KF_SYSTEM_ROOT/home/app1" "$KF_RESTORE_WORK_DIR"
export KF_SSH_LOGIN_UID=1000
KF_RESTORE_ACTION=preflight restore
unchanged
if KF_TEST_ETCD_FAIL=1 restore; then exit 1; fi
grep -Fxq original-data "$KF_RESTORE_ETCD_DATA_DIR/original"
[ "$(cat "$KF_SYSTEM_ROOT/var/backups/kubefactory/restore/job-101/recovery")" = rolled_back ]

fixture other_owned_home home/app1/k8s_install
chown 1000 "$KF_SYSTEM_ROOT/home/app1"
# 父路径不再绑定 SSH 登录 UID，也不根据 SUDO_UID 推断目录信任。
KF_RESTORE_ACTION=preflight restore
unchanged
(unset KF_SSH_LOGIN_UID; SUDO_UID=1000 KF_RESTORE_ACTION=preflight restore)
unchanged
export KF_SSH_LOGIN_UID=1000
chown 1001 "$KF_SYSTEM_ROOT/home/app1"
KF_RESTORE_ACTION=preflight restore
unchanged
chmod 0777 "$KF_SYSTEM_ROOT/home/app1"
KF_RESTORE_ACTION=preflight restore
unchanged
if KF_SSH_LOGIN_UID=bad restore; then exit 1; fi
unchanged

fixture login_owned_data home/app1/k8s_install
chown 1000 "$KF_SYSTEM_ROOT/home/app1" "$KF_RESTORE_ETCD_DATA_DIR"
export KF_SSH_LOGIN_UID=1000
if restore; then exit 1; fi
unchanged
chown 0 "$KF_RESTORE_ETCD_DATA_DIR"
chown 1000 "$KF_SYSTEM_ROOT/var/backups/kubefactory/etcd"
KF_RESTORE_ACTION=preflight restore
unchanged
chown 0 "$KF_SYSTEM_ROOT/var/backups/kubefactory/etcd"
chown 1000 "$KF_SYSTEM_ROOT/etc/kubernetes/pki/etcd"
KF_RESTORE_ACTION=preflight restore
unchanged
# 证书自身仍要求 root 所有。
chown 1000 "$KF_SYSTEM_ROOT/etc/kubernetes/pki/etcd/ca.crt"
if restore; then exit 1; fi
unchanged

fixture login_owned_new_data home/app1/k8s_install
chown 1000 "$KF_SYSTEM_ROOT/home/app1"
export KF_SSH_LOGIN_UID=1000
if KF_TEST_LOGIN_OWNED_NEW_DATA=1 restore; then exit 1; fi
unchanged

fixture login_system_work_root var/work/k8s
chown 1000 "$KF_SYSTEM_ROOT/var/work"
chmod 0777 "$KF_SYSTEM_ROOT/var/work"
export KF_SSH_LOGIN_UID=1000
KF_RESTORE_ACTION=preflight restore
unchanged

fixture login_path_scope home/app1/k8s_install
chown 1000 "$KF_SYSTEM_ROOT/home/app1"
export KF_SSH_LOGIN_UID=1000
mkdir "$KF_RESTORE_WORK_DIR-other"
KF_RESTORE_WORK_DIR="$KF_RESTORE_WORK_DIR-other" KF_RESTORE_ACTION=preflight restore
unchanged
if KF_RESTORE_WORK_DIR="$KF_RESTORE_WORK_DIR/../k8s_install" restore; then exit 1; fi
unchanged
mv "$KF_RESTORE_WORK_DIR" "$KF_RESTORE_WORK_DIR-real"
ln -s "$KF_RESTORE_WORK_DIR-real" "$KF_RESTORE_WORK_DIR"
KF_RESTORE_ACTION=preflight restore
unchanged
restore
KF_RESTORE_ACTION=verify restore

# 自定义数据目录不在原工作目录内时，同样不检查父路径属主和写权限。
fixture root_external_data data/k8s
mkdir -p "$KF_SYSTEM_ROOT/custom"
mv "$KF_RESTORE_ETCD_DATA_DIR" "$KF_SYSTEM_ROOT/custom/etcd_root"
sed -i "s|$KF_RESTORE_ETCD_DATA_DIR|$KF_SYSTEM_ROOT/custom/etcd_root|" "$KF_SYSTEM_ROOT/etc/kubernetes/manifests/etcd.yaml"
export KF_RESTORE_ETCD_DATA_DIR="$KF_SYSTEM_ROOT/custom/etcd_root"
KF_RESTORE_ACTION=preflight restore
unchanged
chown 1000 "$KF_SYSTEM_ROOT/custom"
chmod 0777 "$KF_SYSTEM_ROOT/custom"
export KF_SSH_LOGIN_UID=0
KF_RESTORE_ACTION=preflight restore
unchanged
restore
KF_RESTORE_ACTION=verify restore

fixture traversal
if KF_RESTORE_BACKUP_ID=../../outside.db restore; then exit 1; fi
unchanged
sed -i 's|--initial-cluster=cp-a=https://10.0.0.1:2380|--initial-cluster=cp-a=https://10.0.0.1:2380,cp-b=https://10.0.0.2:2380|' \
    "$KF_SYSTEM_ROOT/etc/kubernetes/manifests/etcd.yaml"
if restore; then exit 1; fi
unchanged

fixture kubelet_path_drift
printf 'staticPodPath: /other/manifests\n' > "$KF_SYSTEM_ROOT/var/lib/kubelet/config.yaml"
if restore; then exit 1; fi
unchanged
printf 'staticPodPath: /etc/kubernetes/manifests\n' > "$KF_SYSTEM_ROOT/var/lib/kubelet/config.yaml"
printf '/usr/local/bin/kubelet\0--config=/var/lib/kubelet/config.yaml\0--pod-manifest-path=/other/manifests\0' \
    > "$KF_SYSTEM_ROOT/proc/4321/cmdline"
if restore; then exit 1; fi
unchanged
printf '/usr/local/bin/kubelet\0--config=/other/config.yaml\0' > "$KF_SYSTEM_ROOT/proc/4321/cmdline"
if restore; then exit 1; fi
unchanged
printf '/usr/local/bin/kubelet\0--config\0/var/lib/kubelet/config.yaml\0' > "$KF_SYSTEM_ROOT/proc/4321/cmdline"
KF_RESTORE_ACTION=preflight restore
unchanged
printf 'staticPodURL: https://example.invalid/manifest\n' >> "$KF_SYSTEM_ROOT/var/lib/kubelet/config.yaml"
if restore; then exit 1; fi
unchanged

fixture success
restore
grep -Fxq restored-data "$KF_RESTORE_ETCD_DATA_DIR/member/snap/db"
grep -Fxq original-data "${KF_RESTORE_ETCD_DATA_DIR}.before-restore-101/original"
[ "$(cat "$KF_SYSTEM_ROOT/var/backups/kubefactory/restore/job-101/result")" = success ]
[ -f "$KF_SYSTEM_ROOT/etc/kubernetes/manifests/etcd.yaml" ]
grep -q 'etcdutl snapshot restore .*--bump-revision=1000000000000 --mark-compacted' "$KF_TEST_LOG"
[ "$(grep -n 'etcdutl snapshot restore ' "$KF_TEST_LOG" | tail -1 | cut -d: -f1)" \
    -lt "$(grep -n 'systemctl stop kubelet' "$KF_TEST_LOG" | head -1 | cut -d: -f1)" ]

fixture rollback
if KF_TEST_ETCD_FAIL=1 restore; then exit 1; fi
grep -Fxq original-data "$KF_RESTORE_ETCD_DATA_DIR/original"
[ -f "$KF_SYSTEM_ROOT/etc/kubernetes/manifests/etcd.yaml" ]
[ "$(cat "$KF_SYSTEM_ROOT/var/backups/kubefactory/restore/job-101/result")" = failed ]
grep -q 'systemctl start kubelet' "$KF_TEST_LOG"
[ "$(cat "$KF_SYSTEM_ROOT/var/backups/kubefactory/restore/job-101/recovery")" = rolled_back ]

fixture api_exposed
if KF_TEST_HEALTH_FAIL=1 restore; then exit 1; fi
grep -Fxq restored-data "$KF_RESTORE_ETCD_DATA_DIR/member/snap/db"
grep -Fxq original-data "${KF_RESTORE_ETCD_DATA_DIR}.before-restore-101/original"
[ ! -f "$KF_SYSTEM_ROOT/etc/kubernetes/manifests/etcd.yaml" ]
[ ! -f "$KF_SYSTEM_ROOT/etc/kubernetes/manifests/kube-apiserver.yaml" ]
[ "$(cat "$KF_SYSTEM_ROOT/var/backups/kubefactory/restore/job-101/recovery")" = manual_required ]
grep -Fq 'API 已开放后发生失败' "$TMP/result.log"
! grep -q 'systemctl start kubefactory-etcd-backup.timer' "$KF_TEST_LOG"

fixture worker_not_ready
if KF_TEST_NODE_NOT_READY=1 restore; then exit 1; fi
grep -Fq 'API 已就绪，但原拓扑中仍有节点未 Ready' "$KF_SYSTEM_ROOT/var/backups/kubefactory/restore/job-101/health.txt"
grep -Fxq restored-data "$KF_RESTORE_ETCD_DATA_DIR/member/snap/db"

fixture signal_before_api
if KF_TEST_ETCD_TERM=1 restore; then exit 1; fi
grep -Fxq original-data "$KF_RESTORE_ETCD_DATA_DIR/original"
[ -f "$KF_SYSTEM_ROOT/etc/kubernetes/manifests/etcd.yaml" ]
[ "$(cat "$KF_SYSTEM_ROOT/var/backups/kubefactory/restore/job-101/recovery")" = rolled_back ]

fixture signal_after_api
if KF_TEST_API_TERM=1 restore; then exit 1; fi
grep -Fxq restored-data "$KF_RESTORE_ETCD_DATA_DIR/member/snap/db"
grep -Fxq original-data "${KF_RESTORE_ETCD_DATA_DIR}.before-restore-101/original"
[ ! -f "$KF_SYSTEM_ROOT/etc/kubernetes/manifests/etcd.yaml" ]
[ "$(cat "$KF_SYSTEM_ROOT/var/backups/kubefactory/restore/job-101/recovery")" = manual_required ]

fixture kubelet_stuck
if KF_TEST_KUBELET_STUCK=1 restore; then exit 1; fi
grep -Fxq original-data "$KF_RESTORE_ETCD_DATA_DIR/original"
[ ! -e "${KF_RESTORE_ETCD_DATA_DIR}.before-restore-101" ]
[ "$(cat "$KF_SYSTEM_ROOT/var/backups/kubefactory/restore/job-101/recovery")" = manual_required ]

fixture cannot_stop
if KF_TEST_STILL_RUNNING=1 restore; then exit 1; fi
grep -Fxq original-data "$KF_RESTORE_ETCD_DATA_DIR/original"
[ ! -e "${KF_RESTORE_ETCD_DATA_DIR}.before-restore-101" ]
[ ! -f "$KF_SYSTEM_ROOT/etc/kubernetes/manifests/etcd.yaml" ]
grep -Fq '原环境自动回切未完成' "$TMP/result.log"

printf 'etcd restore isolated tests passed\n'
