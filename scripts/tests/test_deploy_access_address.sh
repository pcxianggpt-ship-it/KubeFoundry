#!/usr/bin/env bash

#===============================================================================
# 脚本名称：test_deploy_access_address.sh
# 功能：验证 deploy.sh 的访问地址提示和旧/新服务接管保护
# 作者：KubeFactory Team
# 版本：1.0.0
#===============================================================================

set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
PROJECT_ROOT="$(cd -- "${SCRIPT_DIR}/../.." && pwd -P)"
DEPLOY_SCRIPT="${PROJECT_ROOT}/deploy.sh"
TEST_ROOT="$(mktemp -d -t kf-deploy-address-test.XXXXXXXX)"
MOCK_BIN="${TEST_ROOT}/bin"
SERVICE_DIR="${TEST_ROOT}/systemd"
EXTRACTED_FUNCTIONS="${TEST_ROOT}/deploy-functions.sh"
CALL_LOG="${TEST_ROOT}/calls.log"

cleanup() {
    rm -rf -- "${TEST_ROOT}"
}
trap cleanup EXIT

mkdir -p "${MOCK_BIN}" "${SERVICE_DIR}"
: > "${CALL_LOG}"

cat > "${MOCK_BIN}/ip" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
printf 'ip %s\n' "$*" >> "${CALL_LOG}"
case "$*" in
    '-4 route show default') printf '%s\n' "${MOCK_ROUTE_OUTPUT:-}" ;;
    '-o -4 addr show dev '*) printf '%s\n' "${MOCK_ADDR_OUTPUT:-}" ;;
    *) exit 1 ;;
esac
EOF

cat > "${MOCK_BIN}/hostname" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
printf 'hostname %s\n' "$*" >> "${CALL_LOG}"
[ "$*" = '-I' ] || exit 1
printf '%s\n' "${MOCK_HOSTNAME_OUTPUT:-}"
EOF

cat > "${MOCK_BIN}/systemctl" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
printf 'systemctl %s\n' "$*" >> "${CALL_LOG}"
if [ "${1:-}" = show ]; then
    printf '%s\n' "${MOCK_SYSTEMCTL_SHOW:-not-found}"
fi
EOF

chmod 0755 "${MOCK_BIN}/ip" "${MOCK_BIN}/hostname" "${MOCK_BIN}/systemctl"
export PATH="${MOCK_BIN}:${PATH}"
export CALL_LOG MOCK_ROUTE_OUTPUT MOCK_ADDR_OUTPUT MOCK_HOSTNAME_OUTPUT

sed -n '/^show_access_address() {/,/^}/p' "${DEPLOY_SCRIPT}" > "${EXTRACTED_FUNCTIONS}"
sed -n '/^stop_existing_services() {/,/^}/p' "${DEPLOY_SCRIPT}" >> "${EXTRACTED_FUNCTIONS}"
grep -Fq 'show_access_address() {' "${EXTRACTED_FUNCTIONS}"
grep -Fq 'stop_existing_services() {' "${EXTRACTED_FUNCTIONS}"

log_info() { printf 'INFO %s\n' "$*"; }
log_success() { printf 'SUCCESS %s\n' "$*"; }
log_error() { printf 'ERROR %s\n' "$*" >&2; }

# shellcheck disable=SC1090
source "${EXTRACTED_FUNCTIONS}"

pass_count=0

assert_contains() {
    local actual="$1" expected="$2" label="$3"
    [[ "${actual}" == *"${expected}"* ]] || {
        printf '断言失败：%s\n实际输出：%s\n期望包含：%s\n' "${label}" "${actual}" "${expected}" >&2
        exit 1
    }
    pass_count=$((pass_count + 1))
}

assert_not_contains() {
    local actual="$1" unexpected="$2" label="$3"
    [[ "${actual}" != *"${unexpected}"* ]] || {
        printf '断言失败：%s\n不应包含：%s\n' "${label}" "${unexpected}" >&2
        exit 1
    }
    pass_count=$((pass_count + 1))
}

assert_file() {
    local file="$1" label="$2"
    [ -f "${file}" ] || { printf '断言失败：%s\n' "${label}" >&2; exit 1; }
    pass_count=$((pass_count + 1))
}

assert_no_service_action() {
    local label="$1"
    if grep -Eq '^systemctl (stop|disable) ' "${CALL_LOG}"; then
        printf '断言失败：%s\n调用记录：\n%s\n' "${label}" "$(cat "${CALL_LOG}")" >&2
        exit 1
    fi
    pass_count=$((pass_count + 1))
}

PORT=18080
output=""

# 默认路由网卡地址优先，hostname -I 的地址不应覆盖它。
MOCK_ROUTE_OUTPUT='default via 10.2.10.1 dev eth0 proto dhcp'
MOCK_ADDR_OUTPUT='2: eth0    inet 10.2.10.192/24 brd 10.2.10.255 scope global eth0'
MOCK_HOSTNAME_OUTPUT='192.0.2.99'
output="$(show_access_address 2>&1)"
assert_contains "${output}" '访问地址: http://10.2.10.192:18080' '默认路由 IPv4 地址和端口'
assert_not_contains "${output}" '192.0.2.99' '默认路由优先于 hostname -I'

# 无默认路由地址时回退到 hostname -I 的第一个有效 IPv4。
MOCK_ROUTE_OUTPUT=''
MOCK_ADDR_OUTPUT=''
MOCK_HOSTNAME_OUTPUT='127.0.0.1 192.0.2.55 10.0.0.8'
output="$(show_access_address 2>&1)"
assert_contains "${output}" '访问地址: http://192.0.2.55:18080' 'hostname IPv4 回退'

# IPv6 地址必须使用方括号，避免与端口分隔混淆。
MOCK_HOSTNAME_OUTPUT='127.0.0.1 ::1 fe80::1 2001:db8::20'
output="$(show_access_address 2>&1)"
assert_contains "${output}" '访问地址: http://[2001:db8::20]:18080' 'hostname IPv6 回退与方括号'

# 没有可用地址时显示本地回退提示和 127.0.0.1 访问地址。
MOCK_HOSTNAME_OUTPUT='127.0.0.1 ::1 fe80::1'
output="$(show_access_address 2>&1)"
assert_contains "${output}" '未检测到可用网卡 IP' '无 IP 回退提示'
assert_contains "${output}" '访问地址: http://127.0.0.1:18080' '无 IP 本地地址回退'

TEST_MODE=0
SERVICE_NAME=kubefactory-web
APP_DIR="${TEST_ROOT}/app"
DATA_DIR="${TEST_ROOT}/data"
export SERVICE_DIR APP_DIR DATA_DIR SERVICE_NAME TEST_MODE CALL_LOG

write_unit() {
    local name="$1" working_directory="$2" data_directory="$3"
    cat > "${SERVICE_DIR}/${name}.service" <<EOF
[Service]
WorkingDirectory=${working_directory}
Environment=KF_DATA_DIR=${data_directory}
EOF
}

rm -f -- "${CALL_LOG}" "${SERVICE_DIR}"/*.service
: > "${CALL_LOG}"
write_unit kubefactory-web "${APP_DIR}" "${DATA_DIR}"
write_unit kubefoundry-web "${APP_DIR}" "${DATA_DIR}"
stop_existing_services
grep -Fxq 'systemctl stop kubefactory-web.service' "${CALL_LOG}"
grep -Fxq 'systemctl stop kubefoundry-web.service' "${CALL_LOG}"
grep -Fxq 'systemctl disable kubefoundry-web.service' "${CALL_LOG}"
assert_file "${SERVICE_DIR}/kubefactory-web.service" '当前服务单元保留'
[ ! -e "${SERVICE_DIR}/kubefoundry-web.service" ] || {
    printf '断言失败：旧服务单元未删除\n' >&2
    exit 1
}
pass_count=$((pass_count + 4))

# 不同部署目录的服务必须拒绝接管，且不得执行 stop/disable。
rm -f -- "${CALL_LOG}" "${SERVICE_DIR}"/*.service
: > "${CALL_LOG}"
write_unit kubefactory-web "${APP_DIR}" "${DATA_DIR}"
write_unit kubefoundry-web "${TEST_ROOT}/other-app" "${DATA_DIR}"
if stop_existing_services 2>/dev/null; then
    printf '断言失败：不同部署目录的旧服务未被拒绝\n' >&2
    exit 1
fi
assert_no_service_action '不同部署目录拒绝时不调用 stop/disable'

# 符号链接服务单元必须拒绝接管，且不得执行 stop/disable。
rm -f -- "${CALL_LOG}" "${SERVICE_DIR}"/*.service
: > "${CALL_LOG}"
write_unit kubefactory-web "${APP_DIR}" "${DATA_DIR}"
write_unit "foreign" "${APP_DIR}" "${DATA_DIR}"
ln -s -- "${SERVICE_DIR}/foreign.service" "${SERVICE_DIR}/kubefoundry-web.service"
if stop_existing_services 2>/dev/null; then
    printf '断言失败：符号链接服务未被拒绝\n' >&2
    exit 1
fi
assert_no_service_action '符号链接拒绝时不调用 stop/disable'

printf 'deploy.sh 访问地址与服务接管测试通过：%d 项\n' "${pass_count}"
