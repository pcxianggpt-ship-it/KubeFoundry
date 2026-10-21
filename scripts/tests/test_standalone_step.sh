#!/bin/bash

set -o errexit -o nounset -o pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
TMP=$(mktemp -d)
trap 'rm -rf -- "${TMP}"' EXIT

[ "$(id -u)" -eq 0 ] || {
    printf '%s\n' 'standalone step tests require root' >&2
    exit 1
}

PROJECT="${TMP}/project"
BIN="${PROJECT}/scripts"
mkdir -p "${BIN}/steps" "${BIN}/verify" "${BIN}/lib"
cp "${ROOT}/scripts/run-step.sh" "${BIN}/run-step.sh"
cp "${ROOT}/scripts/lib/logger.sh" "${BIN}/lib/logger.sh"
cp "${ROOT}/scripts/lib/managed_config.sh" "${BIN}/lib/managed_config.sh"
cp "${ROOT}/scripts/lib/phase3.sh" "${BIN}/lib/phase3.sh"
chmod 0755 "${BIN}/run-step.sh"

OUTPUT="${TMP}/step-output"
MARKER="${TMP}/not-selected.marker"
LOG_FILE="${TMP}/runner.log"
SECRET='runtime-secret-must-not-be-printed'

cat > "${BIN}/steps/test-step.sh" <<'EOF'
#!/bin/bash
set -o errexit -o nounset -o pipefail

source ./managed_config.sh
source ./phase3.sh
source ./logger.sh

type kf_sha256 >/dev/null
type phase3_init >/dev/null
log_info '测试步骤日志'
{
    printf 'value=%s\n' "${TEST_VALUE}"
    printf 'arg1=%s\n' "${1}"
    printf 'arg2=%s\n' "${2}"
    printf 'project=%s\n' "${PROJECT_ROOT}"
    printf 'cwd=%s\n' "${PWD}"
    printf 'temp_mode=%s\n' "$(stat -c '%a' .)"
    printf 'runtime_mode=%s\n' "$(stat -c '%a' ./runtime.env)"
    printf 'step_mode=%s\n' "$(stat -c '%a' ./step.sh)"
    printf 'managed_mode=%s\n' "$(stat -c '%a' ./managed_config.sh)"
    printf 'phase3_mode=%s\n' "$(stat -c '%a' ./phase3.sh)"
} > "${TEST_OUTPUT}"

if [ "${TEST_FAIL:-0}" = 1 ]; then
    exit 23
fi
EOF
chmod 0755 "${BIN}/steps/test-step.sh"
cp "${BIN}/steps/test-step.sh" "${BIN}/verify/test-verify.sh"
chmod 0755 "${BIN}/verify/test-verify.sh"

cat > "${BIN}/steps/not-selected.sh" <<EOF
#!/bin/bash
printf '%s\n' 'not-selected' > "${MARKER}"
exit 99
EOF
chmod 0755 "${BIN}/steps/not-selected.sh"

RUNTIME="${TMP}/runtime.env"
cat > "${RUNTIME}" <<EOF
TEST_OUTPUT=$(printf '%q' "${OUTPUT}")
TEST_VALUE=env-value
TEST_SECRET=$(printf '%q' "${SECRET}")
TEST_FAIL=0
EOF
chmod 0600 "${RUNTIME}"

HELP_LOG="${TMP}/help.log"
help_output=$(LOG_FILE="${HELP_LOG}" bash "${BIN}/run-step.sh" --help)
grep -Fq '用法' <<< "${help_output}"
[ ! -e "${HELP_LOG}" ]

pushd "${TMP}" >/dev/null
if standalone_output=$(LOG_FILE="${LOG_FILE}" bash "${BIN}/run-step.sh" \
    scripts/steps/test-step.sh "${RUNTIME}" first 'second value' 2>&1); then
    standalone_status=0
else
    standalone_status=$?
fi
popd >/dev/null
test "${standalone_status}" -eq 0
grep -Fq '开始独立执行步骤' <<< "${standalone_output}"
grep -Fq '测试步骤日志' <<< "${standalone_output}"
grep -Fq '测试步骤日志' "${LOG_FILE}"
! grep -Fq "${SECRET}" <<< "${standalone_output}"
! grep -Fq "${SECRET}" "${LOG_FILE}"
grep -Fxq 'value=env-value' "${OUTPUT}"
grep -Fxq 'arg1=first' "${OUTPUT}"
grep -Fxq 'arg2=second value' "${OUTPUT}"
grep -Fxq "project=${PROJECT}" "${OUTPUT}"
grep -Fxq 'temp_mode=700' "${OUTPUT}"
grep -Fxq 'runtime_mode=600' "${OUTPUT}"
grep -Fxq 'step_mode=600' "${OUTPUT}"
grep -Fxq 'managed_mode=600' "${OUTPUT}"
grep -Fxq 'phase3_mode=600' "${OUTPUT}"
staging_dir=$(sed -n 's/^cwd=//p' "${OUTPUT}")
[ -n "${staging_dir}" ]
[ ! -d "${staging_dir}" ]
[ ! -e "${MARKER}" ]

verify_output="${TMP}/verify-output"
sed "s#TEST_OUTPUT=.*#TEST_OUTPUT=$(printf '%q' "${verify_output}")#" "${RUNTIME}" > "${TMP}/verify-runtime.env"
chmod 0600 "${TMP}/verify-runtime.env"
LOG_FILE="${TMP}/verify.log" bash "${BIN}/run-step.sh" "${PROJECT}/scripts/verify/test-verify.sh" \
    "${TMP}/verify-runtime.env" verify-arg verify-value >/dev/null
grep -Fxq 'arg1=verify-arg' "${verify_output}"

ln -s "${BIN}/steps/test-step.sh" "${BIN}/steps/link.sh"
if LOG_FILE="${TMP}/symlink.log" bash "${BIN}/run-step.sh" scripts/steps/link.sh "${RUNTIME}" > "${TMP}/symlink.out" 2>&1; then
    printf '%s\n' '符号链接步骤未被拒绝' >&2
    exit 1
fi
grep -Fq '普通非符号链接文件' "${TMP}/symlink.out"

cat > "${TMP}/outside.sh" <<'EOF'
#!/bin/bash
exit 0
EOF
chmod 0755 "${TMP}/outside.sh"
if LOG_FILE="${TMP}/outside.log" bash "${BIN}/run-step.sh" "${TMP}/outside.sh" "${RUNTIME}" > "${TMP}/outside.out" 2>&1; then
    printf '%s\n' '仓库外步骤未被拒绝' >&2
    exit 1
fi
grep -Fq '必须位于仓库 scripts/steps 或 scripts/verify 目录下' "${TMP}/outside.out"

ln -s "${RUNTIME}" "${TMP}/runtime-link.env"
if LOG_FILE="${TMP}/runtime-link.log" bash "${BIN}/run-step.sh" scripts/steps/test-step.sh \
    "${TMP}/runtime-link.env" first second > "${TMP}/runtime-link.out" 2>&1; then
    printf '%s\n' 'runtime.env 符号链接未被拒绝' >&2
    exit 1
fi
grep -Fq '普通非符号链接文件' "${TMP}/runtime-link.out"

cp "${RUNTIME}" "${TMP}/runtime-weak.env"
chmod 0660 "${TMP}/runtime-weak.env"
if LOG_FILE="${TMP}/runtime-weak.log" bash "${BIN}/run-step.sh" scripts/steps/test-step.sh \
    "${TMP}/runtime-weak.env" first second > "${TMP}/runtime-weak.out" 2>&1; then
    printf '%s\n' '不安全 runtime.env 权限未被拒绝' >&2
    exit 1
fi
grep -Fq '组或其他用户可写' "${TMP}/runtime-weak.out"

cp "${RUNTIME}" "${TMP}/runtime-fail.env"
printf 'TEST_FAIL=1\n' >> "${TMP}/runtime-fail.env"
chmod 0600 "${TMP}/runtime-fail.env"
if LOG_FILE="${TMP}/failure.log" bash "${BIN}/run-step.sh" scripts/steps/test-step.sh \
    "${TMP}/runtime-fail.env" first 'second value' > "${TMP}/failure.out" 2>&1; then
    printf '%s\n' '步骤失败未传播' >&2
    exit 1
else
    failure_status=$?
fi
test "${failure_status}" -eq 23
grep -Fq '退出码: 23' "${TMP}/failure.out"
staging_dir=$(sed -n 's/^cwd=//p' "${OUTPUT}")
[ ! -d "${staging_dir}" ]

printf 'standalone step tests passed\n'
