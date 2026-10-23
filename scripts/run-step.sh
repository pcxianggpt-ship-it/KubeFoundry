#!/bin/bash

#===============================================================================
# 脚本名称：run-step.sh
# 功能：在隔离临时目录中独立执行受信任的步骤或验证脚本
# 作者：KubeFactory Team
# 版本：1.0.0
#===============================================================================

set -o errexit -o nounset -o pipefail

usage() {
    cat <<'EOF'
用法：
  bash scripts/run-step.sh <scripts/steps 或 scripts/verify 下的脚本> \
      <绝对路径 runtime.env> [原脚本位置参数 ...]

示例：
  LOG_FILE=/var/log/kubefactory/standalone.log \
    bash scripts/run-step.sh \
      scripts/steps/phase2_k8s_base/16-install-containerd.sh \
      /etc/kubefactory/runtime.env

说明：
  - 入口要求 root；runtime.env 会被 source，请仅传入明确可信的普通文件。
  - 目标脚本必须是仓库 scripts/steps 或 scripts/verify 下的普通 .sh 文件。
  - 入口只准备脚本和本地 Shell 库，不安装依赖，也不创建 /tmp/k8s 介质。
  - runtime.env 中的环境变量及原脚本位置参数会传给目标脚本。
EOF
}

if [ "$#" -eq 1 ] && [ "$1" = '--help' ]; then
    usage
    exit 0
fi

if [ "$#" -lt 2 ]; then
    usage >&2
    exit 2
fi

runner_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
PROJECT_ROOT=$(cd -- "${runner_dir}/.." && pwd -P)
STEPS_ROOT="${PROJECT_ROOT}/scripts/steps"
VERIFY_ROOT="${PROJECT_ROOT}/scripts/verify"

if [ "$(id -u)" -ne 0 ]; then
    printf '%s\n' '独立步骤入口必须由 root 执行' >&2
    exit 4
fi

LOG_FILE="${LOG_FILE:-/tmp/kubefactory_install.log}"
export LOG_FILE
log_dir=$(dirname -- "${LOG_FILE}")
mkdir -p -- "${log_dir}" || {
    printf '%s\n' '无法创建 LOG_FILE 所在目录' >&2
    exit 1
}
source "${PROJECT_ROOT}/scripts/lib/logger.sh" || {
    printf '%s\n' '无法加载 KubeFactory 日志库' >&2
    exit 1
}

fail() {
    log_error "$1"
    exit 2
}

[ -d "${STEPS_ROOT}" ] && [ -d "${VERIFY_ROOT}" ] \
    || fail '仓库缺少 scripts/steps 或 scripts/verify 目录'
command -v realpath >/dev/null 2>&1 || fail '缺少 realpath，无法校验脚本路径'
command -v install >/dev/null 2>&1 || fail '缺少 install，无法准备隔离执行目录'

target_input="$1"
runtime_input="$2"
shift 2
step_args=("$@")

case "${target_input}" in
    *$'\n'*|*$'\r'*) fail '步骤脚本路径包含非法换行符' ;;
esac
if [[ "${target_input}" = /* ]]; then
    target_candidate="${target_input}"
else
    target_candidate="${PROJECT_ROOT}/${target_input#./}"
fi
[ -f "${target_candidate}" ] && [ ! -L "${target_candidate}" ] \
    || fail '步骤脚本必须是仓库内现有的普通非符号链接文件'
target_path=$(realpath -e -- "${target_candidate}") \
    || fail '步骤脚本路径解析失败'
[ -f "${target_path}" ] && [ ! -L "${target_path}" ] \
    || fail '步骤脚本必须是普通非符号链接文件'
case "${target_path}" in
    "${STEPS_ROOT}"/*.sh|"${VERIFY_ROOT}"/*.sh) ;;
    *) fail '步骤脚本必须位于仓库 scripts/steps 或 scripts/verify 目录下' ;;
esac

case "${runtime_input}" in
    /*) ;;
    *) fail 'runtime.env 必须使用绝对路径' ;;
esac
case "${runtime_input}" in
    *$'\n'*|*$'\r'*) fail 'runtime.env 路径包含非法换行符' ;;
esac
[ -f "${runtime_input}" ] && [ ! -L "${runtime_input}" ] \
    || fail 'runtime.env 必须是现有的普通非符号链接文件'
runtime_path=$(realpath -e -- "${runtime_input}") \
    || fail 'runtime.env 路径解析失败'
[ -f "${runtime_path}" ] && [ ! -L "${runtime_path}" ] \
    || fail 'runtime.env 必须是普通非符号链接文件'
runtime_owner=$(stat -c '%u' -- "${runtime_path}") \
    || fail '无法读取 runtime.env 所有者'
runtime_mode=$(stat -c '%a' -- "${runtime_path}") \
    || fail '无法读取 runtime.env 权限'
current_uid=$(id -u)
[ "${runtime_owner}" = "0" ] || [ "${runtime_owner}" = "${current_uid}" ] \
    || fail 'runtime.env 所有者必须是 root 或当前执行用户'
case "${runtime_mode}" in
    [0-7][0-7][0-7]|[0-7][0-7][0-7][0-7]) ;;
    *) fail 'runtime.env 权限格式无效' ;;
esac
runtime_permissions="${runtime_mode: -3}"
case "${runtime_permissions:1:1}${runtime_permissions:2:1}" in
    *[2367]*) fail 'runtime.env 不得对组或其他用户可写' ;;
esac

target_relative="${target_path#"${PROJECT_ROOT}/"}"
log_info "开始独立执行步骤: ${target_relative}"

run_dir=$(mktemp -d -- "/tmp/kubefactory-run-step.XXXXXXXX") \
    || fail '无法创建独立执行临时目录'

cleanup() {
    local exit_code=$?
    trap - EXIT
    rm -rf -- "${run_dir}" || true
    exit "${exit_code}"
}
trap cleanup EXIT

chmod 0700 -- "${run_dir}" || fail '无法设置独立执行临时目录权限'

install -m 0600 -- "${runtime_path}" "${run_dir}/runtime.env" \
    || fail '无法复制 runtime.env 到隔离目录'
install -m 0600 -- "${target_path}" "${run_dir}/step.sh" \
    || fail '无法复制目标步骤脚本到隔离目录'

for dependency in "${PROJECT_ROOT}/scripts/lib/"*.sh; do
    [ -f "${dependency}" ] && [ ! -L "${dependency}" ] \
        || fail '仓库本地 Shell 库必须是普通非符号链接文件'
    install -m 0600 -- "${dependency}" "${run_dir}/$(basename -- "${dependency}")" \
        || fail '无法复制本地 Shell 库到隔离目录'
done

child_script="${run_dir}/run-step-child.sh"
cat > "${child_script}" <<'EOF'
#!/bin/bash

set -o errexit -o nounset -o pipefail

step_args=("$@")
readonly KF_RUN_STEP_DIR KF_RUN_STEP_RUNTIME KF_RUN_STEP_STEP \
    KF_RUN_STEP_PROJECT_ROOT KF_RUN_STEP_LOG_FILE

export PROJECT_ROOT="${KF_RUN_STEP_PROJECT_ROOT}"
export LOG_FILE="${KF_RUN_STEP_LOG_FILE}"
set -a
if ! source "${KF_RUN_STEP_RUNTIME}" >/dev/null 2>&1; then
    exit 70
fi
set +a
set -o errexit -o nounset -o pipefail

export PROJECT_ROOT="${KF_RUN_STEP_PROJECT_ROOT}"
export LOG_FILE="${KF_RUN_STEP_LOG_FILE}"
unset _LOGGER_LOADED
source "${PROJECT_ROOT}/scripts/lib/logger.sh"
cd -- "${KF_RUN_STEP_DIR}"
source "${KF_RUN_STEP_STEP}" "${step_args[@]}"
EOF
chmod 0700 -- "${child_script}" || fail '无法设置隔离执行包装脚本权限'

if KF_RUN_STEP_DIR="${run_dir}" \
    KF_RUN_STEP_RUNTIME="${run_dir}/runtime.env" \
    KF_RUN_STEP_STEP="${run_dir}/step.sh" \
    KF_RUN_STEP_PROJECT_ROOT="${PROJECT_ROOT}" \
    KF_RUN_STEP_LOG_FILE="${LOG_FILE}" \
    bash "${child_script}" "${step_args[@]}"; then
    log_success "独立执行步骤完成: ${target_relative}"
    exit 0
else
    exit_code=$?
    log_error "独立执行步骤失败: ${target_relative}（退出码: ${exit_code}）"
    exit "${exit_code}"
fi
