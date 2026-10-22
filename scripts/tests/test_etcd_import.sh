#!/bin/bash
set -euo pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
if [ "$(id -u)" != 0 ]; then printf 'SKIP: etcd import fixture requires root\n'; exit 0; fi
TMP=$(mktemp -d /tmp/kubefoundry-import-test.XXXXXXXXXX)
trap 'result=$?; if [ "$result" -ne 0 ]; then cat "$TMP/result.log" >&2; fi; rm -rf -- "$TMP"; exit "$result"' EXIT
export KF_SYSTEM_ROOT="$TMP/root" KF_IMPORT_JOB_ID=101 KF_IMPORT_ACTION=register
export KF_IMPORT_BACKUP_ID=kubefoundry-etcd-20261021T010203Z.db
export KF_IMPORT_TOKEN=14f3f081-640e-4a8f-8e5f-d3f065035bdd
tools="$KF_SYSTEM_ROOT/var/lib/kubefoundry/jobs/101/etcd-restore/tools"
backup="$KF_SYSTEM_ROOT/var/backups/kubefoundry/etcd"
mkdir -p "$tools" "$backup" "$KF_SYSTEM_ROOT/etc/kubernetes/manifests" "$KF_SYSTEM_ROOT/run" "$TMP/bin"
chmod 0700 "$backup" "$tools"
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
export KF_IMPORT_SHA256
KF_IMPORT_SHA256=$(sha256sum "$tools/snapshot.db" | cut -d' ' -f1)
bash "$ROOT/scripts/steps/restore/import-etcd.sh" > "$TMP/result.log" 2>&1
id=$(sed -n 's/^__KF_BACKUP_ID__//p' "$TMP/result.log")
[[ "$id" =~ ^kubefoundry-etcd-[0-9]{8}T[0-9]{6}Z\.db$ ]]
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
  *' container inspect '*) printf '%s\n' "${KF_TEST_OWNER:-$KF_IMPORT_TOKEN}" ;;
  *' rm -f '*) [ "${KF_TEST_REMOVE_FAIL:-0}" = 0 ] || exit 1; rm -f -- "$KF_TEST_CONTAINER" ;;
esac
exit 0
EOF
export KF_TEST_CONTAINER="$TMP/container"
container="kubefoundry-etcd-import-$KF_IMPORT_JOB_ID-$KF_IMPORT_TOKEN"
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
printf 'etcd import registration and scoped cleanup tests passed\n'
