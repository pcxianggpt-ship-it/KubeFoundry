#!/bin/bash

#===============================================================================
# 脚本名称：verify-restore-etcd.sh
# 功能：使用同一套严格检查验证 etcd 恢复后的原集群
# 作者：KubeFoundry Team
# 版本：1.0.0
#===============================================================================
set -euo pipefail
script_root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
export KF_RESTORE_ACTION=verify
exec /bin/bash "$script_root/steps/restore/restore-etcd.sh"
