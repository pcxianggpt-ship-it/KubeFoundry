#!/bin/bash

#===============================================================================
# 脚本名称：test_helm_brand_compatibility.sh
# 功能：验证新旧品牌 Helm 所有权证据，所有系统路径重定向到临时目录
# 作者：KubeFactory Team
# 版本：1.0.0
#===============================================================================
set -o errexit -o nounset -o pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
TMP=$(mktemp -d)
trap 'rm -rf -- "${TMP}"' EXIT
system="${TMP}/system"
mkdir -p "${TMP}/media" "${TMP}/payload/linux-amd64"
sed "s|/usr/local/|${system}/usr/local/|g" \
    "${ROOT}/scripts/steps/phase2_k8s_base/29-install-helm.sh" > "${TMP}/install.sh"
sed "s|/usr/local/|${system}/usr/local/|g" \
    "${ROOT}/scripts/verify/phase2_k8s_base/verify-29-install-helm.sh" > "${TMP}/verify.sh"
export PATH="${system}/usr/local/bin:/usr/bin:/bin"
export ARCH=amd64
export KF_COMPONENT_RESOURCE_DIR="${TMP}/media"
log_info() { :; }
log_success() { :; }
log_error() { printf '%s\n' "$*" >&2; }
export -f log_info log_success log_error
printf '#!/bin/bash\nprintf "v4.0.0\\n"\n' > "${TMP}/payload/linux-amd64/helm"
chmod +x "${TMP}/payload/linux-amd64/helm"
export KF_HELM_SHA256
binary_checksum=$(sha256sum "${TMP}/payload/linux-amd64/helm" | awk '{print $1}')
tar -czf "${TMP}/media/helm-v4.0.0-linux-amd64.tar.gz" -C "${TMP}/payload" linux-amd64
KF_HELM_SHA256=$(sha256sum "${TMP}/media/helm-v4.0.0-linux-amd64.tar.gz" | awk '{print $1}')
binary="${system}/usr/local/bin/helm"
new_marker="${system}/usr/local/lib/kubefactory/helm.sha256"
old_marker="${system}/usr/local/lib/kubefoundry/helm.sha256"

fixture() {
    rm -rf -- "${system}"
    mkdir -p "${system}/usr/local/bin" "${system}/usr/local/lib/kubefactory" "${system}/usr/local/lib/kubefoundry"
    cp "${TMP}/payload/linux-amd64/helm" "${binary}"
}
reject_install() {
    if bash "${TMP}/install.sh" > "${TMP}/error.log" 2>&1; then
        printf 'Helm 安装未拒绝无效所有权证据\n' >&2; exit 1
    fi
}
reject_verify() {
    if bash "${TMP}/verify.sh" > "${TMP}/verify-error.log" 2>&1; then
        printf 'Helm 验证未拒绝无效所有权证据\n' >&2; exit 1
    fi
}

# 新安装只写新品牌标记。
fixture
rm -f -- "${binary}"
bash "${TMP}/install.sh"
[ "$(cat "${new_marker}")" = "${binary_checksum}" ]
[ ! -e "${old_marker}" ]
bash "${TMP}/verify.sh"

# 旧标记与实际文件匹配时可以验证、迁移和升级，并保持双读证据一致。
fixture
printf '%s\n' "${binary_checksum}" > "${old_marker}"
bash "${TMP}/verify.sh"
bash "${TMP}/install.sh"
cmp "${new_marker}" "${old_marker}"
printf '#!/bin/bash\nprintf "v4.0.0+gtest\\n"\n' > "${TMP}/payload/linux-amd64/helm"
binary_checksum=$(sha256sum "${TMP}/payload/linux-amd64/helm" | awk '{print $1}')
tar -czf "${TMP}/media/helm-v4.0.0-linux-amd64.tar.gz" -C "${TMP}/payload" linux-amd64
KF_HELM_SHA256=$(sha256sum "${TMP}/media/helm-v4.0.0-linux-amd64.tar.gz" | awk '{print $1}')
bash "${TMP}/install.sh"
cmp "${binary}" "${TMP}/payload/linux-amd64/helm"
cmp "${new_marker}" "${old_marker}"
bash "${TMP}/verify.sh"

# 不允许用有效旧标记绕过损坏/冲突的新标记，也不能覆盖未标记或被替换的二进制。
fixture
reject_install
reject_verify
printf '%s\n' "${binary_checksum}" > "${old_marker}"
printf 'invalid\n' > "${new_marker}"
reject_install
reject_verify
printf '%064d\n' 0 > "${new_marker}"
reject_install
reject_verify
rm -f -- "${new_marker}"
printf '# replaced file\n' >> "${binary}"
reject_install
reject_verify

# 标记和安装文件的符号链接不构成可写入的受管证据。
fixture
printf '%s\n' "${binary_checksum}" > "${TMP}/linked-marker"
ln -s "${TMP}/linked-marker" "${old_marker}"
reject_install
reject_verify
fixture
printf '%s\n' "${binary_checksum}" > "${old_marker}"
rm -f -- "${binary}"
ln -s "${TMP}/payload/linux-amd64/helm" "${binary}"
reject_install
reject_verify

# 离线介质校验失败发生在覆盖任何受管文件之前。
fixture
printf '%s\n' "${binary_checksum}" > "${old_marker}"
printf 'tampered\n' >> "${TMP}/media/helm-v4.0.0-linux-amd64.tar.gz"
reject_install
[ "$(cat "${old_marker}")" = "${binary_checksum}" ]

# 旧受管版本必须触发更新，不能因所有权标记有效而跳过。
tar -czf "${TMP}/media/helm-v4.0.0-linux-amd64.tar.gz" -C "${TMP}/payload" linux-amd64
KF_HELM_SHA256=$(sha256sum "${TMP}/media/helm-v4.0.0-linux-amd64.tar.gz" | awk '{print $1}')
fixture
printf '#!/bin/bash\nprintf "v3.19.0\\n"\n' > "${binary}"
sha256sum "${binary}" | awk '{print $1}' > "${old_marker}"
if bash "${TMP}/verify.sh" > "${TMP}/verify-old.log" 2>&1; then
    printf 'Helm 验证错误接受旧版本\n' >&2; exit 1
else
    [ "$?" -eq 10 ]
fi
bash "${TMP}/install.sh"
bash "${TMP}/verify.sh"

# 同一安装流程支持 ARM64 归档，缺少对应架构时不回退其他文件。
mkdir -p "${TMP}/payload/linux-arm64"
cp "${binary}" "${TMP}/payload/linux-arm64/helm"
tar -czf "${TMP}/media/helm-v4.0.0-linux-arm64.tar.gz" -C "${TMP}/payload" linux-arm64
KF_HELM_SHA256=$(sha256sum "${TMP}/media/helm-v4.0.0-linux-arm64.tar.gz" | awk '{print $1}')
ARCH=arm64 bash "${TMP}/install.sh"
ARCH=riscv64 reject_install
rm -f -- "${TMP}/media/helm-v4.0.0-linux-arm64.tar.gz"
ARCH=arm64 reject_install

# 错误版本、符号链接和重复成员都必须在覆盖受管二进制之前拒绝。
printf '#!/bin/bash\nprintf "v4.0.1\\n"\n' > "${TMP}/payload/linux-amd64/helm"
tar -czf "${TMP}/media/helm-v4.0.0-linux-amd64.tar.gz" -C "${TMP}/payload" linux-amd64
KF_HELM_SHA256=$(sha256sum "${TMP}/media/helm-v4.0.0-linux-amd64.tar.gz" | awk '{print $1}')
reject_install
[ "$(sha256sum "${binary}" | awk '{print $1}')" = "${binary_checksum}" ]
rm -f -- "${TMP}/payload/linux-amd64/helm"
ln -s /etc/passwd "${TMP}/payload/linux-amd64/helm"
tar -czf "${TMP}/media/helm-v4.0.0-linux-amd64.tar.gz" -C "${TMP}/payload" linux-amd64
KF_HELM_SHA256=$(sha256sum "${TMP}/media/helm-v4.0.0-linux-amd64.tar.gz" | awk '{print $1}')
reject_install
rm -f -- "${TMP}/payload/linux-amd64/helm"
cp "${binary}" "${TMP}/payload/linux-amd64/helm"
tar -cf "${TMP}/duplicate.tar" -C "${TMP}/payload" linux-amd64/helm
tar -rf "${TMP}/duplicate.tar" -C "${TMP}/payload" linux-amd64/helm
gzip -c "${TMP}/duplicate.tar" > "${TMP}/media/helm-v4.0.0-linux-amd64.tar.gz"
KF_HELM_SHA256=$(sha256sum "${TMP}/media/helm-v4.0.0-linux-amd64.tar.gz" | awk '{print $1}')
reject_install
[ "$(sha256sum "${binary}" | awk '{print $1}')" = "${binary_checksum}" ]
printf 'Helm brand compatibility tests passed\n'
