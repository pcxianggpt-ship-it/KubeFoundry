#!/bin/bash

#===============================================================================
# 脚本名称：29-install-helm.sh
# 功能：在主控制节点离线安装 KubeFactory 受管 Helm
# 作者：KubeFactory Team
# 版本：0.3.3
#===============================================================================

set -o errexit -o nounset -o pipefail

: "${KF_COMPONENT_RESOURCE_DIR:?缺少任务组件资源目录}"
: "${KF_HELM_SHA256:?缺少 Helm SHA-256 校验和}"
: "${ARCH:?缺少节点架构}"

case "${ARCH}" in
    amd64|arm64) ;;
    *) log_error "不支持的 Helm 架构: ${ARCH}"; exit 1 ;;
esac
helm_archive="${KF_COMPONENT_RESOURCE_DIR}/helm-v4.0.0-linux-${ARCH}.tar.gz"
marker_dir="/usr/local/lib/kubefactory"
marker_file="${marker_dir}/helm.sha256"
# 旧品牌目录只作为兼容读取的所有权证据，新安装仅写新目录。
legacy_marker_file="/usr/local/lib/kubefoundry/helm.sha256"

if [ ! -f "${helm_archive}" ] || [ -L "${helm_archive}" ]; then
    log_error "Helm 离线介质不存在或不是普通文件: ${helm_archive}"
    exit 1
fi

actual_checksum="$(sha256sum "${helm_archive}" | awk '{print $1}')"
if [ "${actual_checksum}" != "${KF_HELM_SHA256}" ]; then
    log_error "Helm 离线介质校验和不匹配"
    exit 1
fi

# 只读取归档中的单个普通二进制，不将归档目录写入系统路径。
helm_member="linux-${ARCH}/helm"
helm_entry="$(tar -tvzf "${helm_archive}" -- "${helm_member}")" || {
    log_error "Helm 归档缺少 ${helm_member} 或无法读取"; exit 1;
}
[ "$(printf '%s\n' "${helm_entry}" | wc -l)" -eq 1 ] && [[ "${helm_entry}" == -* ]] || {
    log_error "Helm 归档必须包含唯一的普通二进制文件"; exit 1;
}
helm_source="$(mktemp)"
trap 'rm -f -- "${helm_source}"' EXIT
tar -xOzf "${helm_archive}" -- "${helm_member}" > "${helm_source}"
[ -s "${helm_source}" ] || { log_error "Helm 归档中的二进制为空"; exit 1; }
chmod 0700 "${helm_source}"
helm_version="$(timeout --foreground "${KF_VERIFY_COMMAND_TIMEOUT:-30s}" "${helm_source}" version --short)" || {
    log_error "Helm 介质版本查询失败或架构不匹配"; exit 1;
}
case "${helm_version}" in
    v4.0.0|v4.0.0+*) ;;
    *) log_error "Helm 介质版本不是 v4.0.0: ${helm_version}"; exit 1 ;;
esac
binary_checksum="$(sha256sum "${helm_source}" | awk '{print $1}')"

existing_helm="$(command -v helm || true)"
if [ -n "${existing_helm}" ] && [ "${existing_helm}" != "/usr/local/bin/helm" ]; then
    log_error "检测到非 KubeFactory 受管 Helm: ${existing_helm}"
    exit 1
fi

installed_checksum=
for candidate in "${marker_file}" "${legacy_marker_file}"; do
    if [ -e "${candidate}" ] || [ -L "${candidate}" ]; then
        [ -f "${candidate}" ] && [ ! -L "${candidate}" ] && [ ! -L "$(dirname "${candidate}")" ] \
            && [ "$(wc -l < "${candidate}")" -eq 1 ] \
            && grep -Eq '^[0-9a-f]{64}$' "${candidate}" || {
            log_error "Helm 受管标记无效，拒绝覆盖"; exit 1;
        }
        candidate_checksum=$(cat "${candidate}")
        [ -z "${installed_checksum}" ] || [ "${installed_checksum}" = "${candidate_checksum}" ] || {
            log_error "新旧 Helm 受管标记不一致，拒绝覆盖"; exit 1;
        }
        installed_checksum=${candidate_checksum}
    fi
done
if [ -e /usr/local/bin/helm ] || [ -L /usr/local/bin/helm ]; then
    [ -f /usr/local/bin/helm ] && [ -x /usr/local/bin/helm ] && [ ! -L /usr/local/bin/helm ] \
        && [ -n "${installed_checksum}" ] \
        && [ "$(sha256sum /usr/local/bin/helm | awk '{print $1}')" = "${installed_checksum}" ] || {
        log_error "现有 Helm 未受管或与受管标记不匹配，拒绝覆盖"; exit 1;
    }
fi
[ ! -L "${marker_dir}" ] || { log_error "Helm 受管目录不能为符号链接"; exit 1; }
mkdir -p "${marker_dir}"
if [ ! -x /usr/local/bin/helm ] || [ "${installed_checksum}" != "${binary_checksum}" ]; then
    install -m 0755 "${helm_source}" /usr/local/bin/helm
fi
printf '%s\n' "${binary_checksum}" > "${marker_file}"
# 同步已存在的旧证据，避免后续双读把已升级的校验和判为冲突。
[ ! -f "${legacy_marker_file}" ] || printf '%s\n' "${binary_checksum}" > "${legacy_marker_file}"

helm version --short >/dev/null
log_success "Helm 离线安装并验证完成"
