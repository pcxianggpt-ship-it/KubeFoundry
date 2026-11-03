#!/bin/bash
set -euo pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
if [ "$(id -u)" != 0 ]; then printf 'SKIP: etcd import fixture requires root\n'; exit 0; fi
TMP=$(mktemp -d /tmp/kubefactory-import-test.XXXXXXXXXX)
trap 'result=$?; if [ "$result" -ne 0 ]; then cat "$TMP/result.log" >&2; fi; rm -rf -- "$TMP"; exit "$result"' EXIT
export KF_SYSTEM_ROOT="$TMP/root" KF_IMPORT_JOB_ID=101 KF_IMPORT_ACTION=register
export KF_IMPORT_BACKUP_ID=kubefactory-etcd-20261021T010203Z.db
export KF_IMPORT_TOKEN=14f3f081-640e-4a8f-8e5f-d3f065035bdd
tools="$KF_SYSTEM_ROOT/var/lib/kubefactory/jobs/101/etcd-restore/tools"
backup="$KF_SYSTEM_ROOT/var/backups/kubefactory/etcd"
mkdir -p "$tools" "$KF_SYSTEM_ROOT/var/backups/kubefoundry/etcd" "$KF_SYSTEM_ROOT/etc/kubernetes/manifests" "$KF_SYSTEM_ROOT/run" "$TMP/bin"
chmod 0700 "$KF_SYSTEM_ROOT/var/backups/kubefoundry/etcd" "$tools"
# 普通账号所有、公共可写的父目录不再阻止导入；目标目录仍保持私有权限。
chown 1002 "$KF_SYSTEM_ROOT/var/lib/kubefactory/jobs/$KF_IMPORT_JOB_ID"
chmod 0777 "$KF_SYSTEM_ROOT/var/lib/kubefactory/jobs/$KF_IMPORT_JOB_ID"
printf 'preserve-old-backup\n' > "$KF_SYSTEM_ROOT/var/backups/kubefoundry/etcd/keep.db"
cp "$ROOT/tools/yq_linux_amd64" "$tools/yq"
cat > "$tools/etcdutl" <<'EOF'
#!/bin/bash
if [ "$1" = version ]; then printf 'etcdutl version: 3.5.15\n'; else printf '{"revision":42,"totalSize":100}\n'; fi
EOF
cat > "$TMP/bin/nerdctl" <<'EOF'
#!/bin/bash
printf 'etcd Version: %s\n' "${KF_TEST_ETCD_VERSION:-3.5.15}"
EOF
chmod 0755 "$tools/yq" "$tools/etcdutl" "$TMP/bin/nerdctl"
export PATH="$TMP/bin:$PATH"
printf 'spec:\n  containers:\n    - name: etcd\n      image: registry:5000/etcd:3.5.15-0\n' > "$KF_SYSTEM_ROOT/etc/kubernetes/manifests/etcd.yaml"
printf 'fixture-snapshot\n' > "$tools/snapshot.db"
chmod 0600 "$tools/snapshot.db"
mkdir -p "$backup"
chown 1001:1001 "$backup"
chmod 0775 "$backup"
export KF_IMPORT_SHA256
KF_IMPORT_SHA256=$(sha256sum "$tools/snapshot.db" | cut -d' ' -f1)
bash "$ROOT/scripts/steps/restore/import-etcd.sh" > "$TMP/result.log" 2>&1
[ "$(stat -c '%u:%g %a' "$backup")" = '1001:1001 775' ]
grep -Fxq preserve-old-backup "$KF_SYSTEM_ROOT/var/backups/kubefoundry/etcd/keep.db"
id=$(sed -n 's/^__KF_BACKUP_ID__//p' "$TMP/result.log")
[[ "$id" =~ ^kubefactory-etcd-[0-9]{8}T[0-9]{6}Z\.db$ ]]
cmp "$tools/snapshot.db" "$backup/$id"
[ "$(stat -c %a "$backup/$id")" = 600 ]
(cd "$backup" && sha256sum --check --strict "$id.sha256")
[ "$("$tools/yq" -p=json -r .revision "$backup/$id.status.json")" = 42 ]
before=$(find "$backup" -maxdepth 1 -type f | wc -l)
if KF_TEST_ETCD_VERSION=3.5.16 bash "$ROOT/scripts/steps/restore/import-etcd.sh" > "$TMP/result.log" 2>&1; then exit 1; fi
[ "$(find "$backup" -maxdepth 1 -type f | wc -l)" = "$before" ]
printf 'corruption' >> "$tools/snapshot.db"
if bash "$ROOT/scripts/steps/restore/import-etcd.sh" > "$TMP/result.log" 2>&1; then exit 1; fi
[ "$(find "$backup" -maxdepth 1 -type f | wc -l)" = "$before" ]
! grep -Eq 'systemctl (stop|restart)|pause_static_pods|switch_data' "$ROOT/scripts/steps/restore/import-etcd.sh"
# 清理必须确认容器不存在或标签属于本任务，查询/删除失败时保留隔离目录。
cat > "$TMP/bin/nerdctl" <<'EOF'
#!/bin/bash
case " $* " in
  *' ps -a '*) [ "${KF_TEST_QUERY_FAIL:-0}" = 0 ] || exit 1; [ ! -e "$KF_TEST_CONTAINER" ] || cat "$KF_TEST_CONTAINER" ;;
  *' container inspect '*)
    case "$*" in
      *'kubefoundry-etcd-import-'*) [[ "$*" = *'"kubefoundry.io/import-id"'* ]] || exit 1 ;;
      *) [[ "$*" = *'"kubefactory.io/import-id"'* ]] || exit 1 ;;
    esac
    printf '%s\n' "${KF_TEST_OWNER:-$KF_IMPORT_TOKEN}" ;;
  *' rm -f '*) [ "${KF_TEST_REMOVE_FAIL:-0}" = 0 ] || exit 1; rm -f -- "$KF_TEST_CONTAINER" ;;
esac
exit 0
EOF
export KF_TEST_CONTAINER="$TMP/container"
container="kubefactory-etcd-import-$KF_IMPORT_JOB_ID-$KF_IMPORT_TOKEN"
inspect="$tools/inspect.$KF_IMPORT_TOKEN"
mkdir "$inspect"
printf 'private-data' > "$inspect/data"
printf '%s\n' "$container" > "$KF_TEST_CONTAINER"
export KF_IMPORT_ACTION=cleanup
if KF_TEST_OWNER=other bash "$ROOT/scripts/steps/restore/import-etcd.sh" > "$TMP/result.log" 2>&1; then exit 1; fi
[ -e "$inspect/data" ] && [ -e "$tools/snapshot.db" ]
if KF_TEST_QUERY_FAIL=1 bash "$ROOT/scripts/steps/restore/import-etcd.sh" > "$TMP/result.log" 2>&1; then exit 1; fi
[ -e "$inspect/data" ]
if KF_TEST_REMOVE_FAIL=1 bash "$ROOT/scripts/steps/restore/import-etcd.sh" > "$TMP/result.log" 2>&1; then exit 1; fi
[ -e "$inspect/data" ]
bash "$ROOT/scripts/steps/restore/import-etcd.sh" > "$TMP/result.log" 2>&1
[ ! -e "$inspect" ] && [ ! -e "$tools/snapshot.db" ] && [ ! -e "$KF_TEST_CONTAINER" ]
[ -e "$backup/$id" ]
# 断传留下的敏感副本按任务定点回收，不能清扫其他任务或未知文件。
printf 'root-partial' > "$tools/snapshot.upload"
printf 'legacy-partial' > "$tools/.kubefactory-upload.ABCDEFGHIJ"
printf 'unrelated' > "$tools/.kubefactory-upload.keep"
chmod 0600 "$tools/snapshot.upload" "$tools/.kubefactory-upload.ABCDEFGHIJ"
mkdir -p "$KF_SYSTEM_ROOT/tmp"
chmod 0700 "$KF_SYSTEM_ROOT/tmp"
transfer="$KF_SYSTEM_ROOT/tmp/kubefactory-etcd-import-$KF_IMPORT_JOB_ID-$KF_IMPORT_TOKEN"
sibling="$KF_SYSTEM_ROOT/tmp/kubefactory-etcd-import-102-$KF_IMPORT_TOKEN"
mkdir -m 0700 "$transfer" "$sibling"
printf 'sudo-partial' > "$transfer/payload"
chmod 0600 "$transfer/payload"
chown 1001:1001 "$transfer" "$transfer/payload"
export KF_SSH_LOGIN_UID=1001
bash "$ROOT/scripts/steps/restore/import-etcd.sh" > "$TMP/result.log" 2>&1
[ ! -e "$tools/snapshot.upload" ] && [ ! -e "$tools/.kubefactory-upload.ABCDEFGHIJ" ] && [ ! -e "$transfer" ]
[ -e "$tools/.kubefactory-upload.keep" ] && [ -d "$sibling" ]
# 目录含未知文件、属主不符或链接时必须失败，留给上层保留 cleanup_pending。
mkdir -m 0700 "$transfer"
chown 1001:1001 "$transfer"
printf 'unknown' > "$transfer/unknown"
if bash "$ROOT/scripts/steps/restore/import-etcd.sh" > "$TMP/result.log" 2>&1; then exit 1; fi
[ -e "$transfer/unknown" ]
rm -- "$transfer/unknown"
chown 1002:1002 "$transfer"
if bash "$ROOT/scripts/steps/restore/import-etcd.sh" > "$TMP/result.log" 2>&1; then exit 1; fi
[ -d "$transfer" ]
chown 1001:1001 "$transfer"
ln -s "$backup/$id" "$transfer/payload"
if bash "$ROOT/scripts/steps/restore/import-etcd.sh" > "$TMP/result.log" 2>&1; then exit 1; fi
[ -L "$transfer/payload" ] && [ -e "$backup/$id" ]
rm -- "$transfer/payload"
# 工具目录已经不存在时，也要检查固定登录暂存目录，而不是提前宣告清理成功。
export KF_IMPORT_JOB_ID=103
missing="$KF_SYSTEM_ROOT/tmp/kubefactory-etcd-import-$KF_IMPORT_JOB_ID-$KF_IMPORT_TOKEN"
mkdir -m 0700 "$missing"
printf 'private' > "$missing/payload"
chmod 0600 "$missing/payload"
chown 1001:1001 "$missing" "$missing/payload"
bash "$ROOT/scripts/steps/restore/import-etcd.sh" > "$TMP/result.log" 2>&1
[ ! -e "$missing" ] && [ -d "$sibling" ]

# 旧版残留必须按旧名称及旧标签清理，失败时不得宣告成功。
export KF_IMPORT_JOB_ID=104
old_tools="$KF_SYSTEM_ROOT/var/lib/kubefoundry/jobs/104/etcd-restore/tools"
old_transfer="$KF_SYSTEM_ROOT/tmp/kubefoundry-etcd-import-104-$KF_IMPORT_TOKEN"
mkdir -p "$old_tools/inspect.$KF_IMPORT_TOKEN"
chmod 0700 "$old_tools"
printf 'sensitive' > "$old_tools/snapshot.db"
printf 'sensitive' > "$old_tools/.kubefoundry-upload.ABCDEFGHIJ"
chmod 0600 "$old_tools/snapshot.db" "$old_tools/.kubefoundry-upload.ABCDEFGHIJ"
mkdir -m 0700 "$old_transfer"
printf sensitive > "$old_transfer/payload"
chmod 0600 "$old_transfer/payload"
chown 1001:1001 "$old_transfer" "$old_transfer/payload"
printf '%s\n' "kubefoundry-etcd-import-104-$KF_IMPORT_TOKEN" > "$KF_TEST_CONTAINER"
if KF_TEST_OWNER=foreign bash "$ROOT/scripts/steps/restore/import-etcd.sh" > "$TMP/result.log" 2>&1; then exit 1; fi
[ -e "$old_tools/snapshot.db" ] && [ -e "$old_transfer/payload" ]
bash "$ROOT/scripts/steps/restore/import-etcd.sh" > "$TMP/result.log" 2>&1
[ ! -e "$old_tools/snapshot.db" ] && [ ! -e "$old_tools/.kubefoundry-upload.ABCDEFGHIJ" ]
[ ! -e "$old_transfer" ] && [ ! -e "$KF_TEST_CONTAINER" ]
[ -e "$backup/$id" ] && [ -d "$sibling" ]
printf 'etcd import registration and scoped cleanup tests passed\n'
