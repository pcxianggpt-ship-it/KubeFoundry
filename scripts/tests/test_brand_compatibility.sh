#!/bin/bash

#===============================================================================
# 脚本名称：test_brand_compatibility.sh
# 功能：验证工程改名后旧配置标记和清理基线的兼容与冲突保护
# 作者：KubeFactory Team
# 版本：1.0.0
#===============================================================================
set -euo pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
TMP=$(mktemp -d)
trap 'rm -rf -- "$TMP"' EXIT
export KF_MANAGED_STATE_DIR="$TMP/state"
source "$ROOT/scripts/lib/managed_config.sh"

printf '%s\n' '# Managed by KubeFoundry v0.3.2' 'original' > "$TMP/old.conf"
kf_require_owned_or_absent "$TMP/old.conf"
printf '%s\n' 'user-owned' '# Managed by KubeFoundry v0.3.2' > "$TMP/foreign.conf"
if kf_require_owned_or_absent "$TMP/foreign.conf"; then exit 1; fi

printf '%s\n' '127.0.0.1 localhost' '# >>>KubeFoundry>>>' '10.0.0.1 old' '# <<<KubeFoundry<<<' > "$TMP/hosts"
printf '%s\n' '10.0.0.2 new' > "$TMP/content"
kf_replace_managed_block "$TMP/hosts" '# >>>KubeFactory>>>' '# <<<KubeFactory<<<' "$TMP/content"
grep -Fxq '127.0.0.1 localhost' "$TMP/hosts"
grep -Fxq '10.0.0.2 new' "$TMP/hosts"
! grep -Fq KubeFoundry "$TMP/hosts"
[ "$(grep -Fxc '# >>>KubeFactory>>>' "$TMP/hosts")" = 1 ]
printf '%s\n' '# >>>KubeFoundry>>>' 'incomplete' >> "$TMP/hosts"
cp "$TMP/hosts" "$TMP/unchanged"
if kf_replace_managed_block "$TMP/hosts" '# >>>KubeFactory>>>' '# <<<KubeFactory<<<' "$TMP/content"; then exit 1; fi
cmp "$TMP/hosts" "$TMP/unchanged"

# 提取实际重置函数，在隔离文件中验证旧标记可清理，普通内容不受影响。
for function_name in managed_block_exists validate_managed_block remove_managed_block managed_file_is_owned; do
    sed -n "/^${function_name}() {/,/^}/p" "$ROOT/scripts/steps/reset/reset-kubernetes-node.sh"
done > "$TMP/reset-functions.sh"
log_info() { :; }
fail() { printf '%s\n' "$*" >&2; return 1; }
source "$TMP/reset-functions.sh"
managed_file_is_owned "$TMP/old.conf"
printf '%s\n' 'user-before' '# >>>KubeFoundry sysctl>>>' 'old-managed' '# <<<KubeFoundry sysctl<<<' 'user-after' > "$TMP/sysctl.conf"
validate_managed_block "$TMP/sysctl.conf" '# >>>KubeFactory sysctl>>>' '# <<<KubeFactory sysctl<<<'
remove_managed_block "$TMP/sysctl.conf" '# >>>KubeFactory sysctl>>>' '# <<<KubeFactory sysctl<<<'
printf '%s\n' user-before user-after > "$TMP/expected"
cmp "$TMP/expected" "$TMP/sysctl.conf"

# 改名后沿用旧基线目录；双目录冲突不得静默丢掉其中任意一份。
sed "s|/var/lib/kubefactory|$TMP/new|g; s|/var/lib/kubefoundry|$TMP/old|g" \
    "$ROOT/scripts/lib/managed_config.sh" > "$TMP/managed-copy.sh"
mkdir -p "$TMP/old/managed-config/baseline"
printf 'original-baseline\n' > "$TMP/old/managed-config/baseline/probe"
(
    unset KF_MANAGED_STATE_DIR
    source "$TMP/managed-copy.sh"
    [ "$KF_MANAGED_STATE_DIR" = "$TMP/old/managed-config" ]
    grep -Fxq original-baseline "$KF_MANAGED_STATE_DIR/baseline/probe"
)
mkdir -p "$TMP/new/managed-config"
if (unset KF_MANAGED_STATE_DIR; source "$TMP/managed-copy.sh") 2>/dev/null; then exit 1; fi

printf '[PASS] 改名后的旧所有权标记、原子替换和重置保护通过\n'
