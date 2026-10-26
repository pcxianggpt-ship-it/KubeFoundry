#!/bin/bash

set -euo pipefail

PROJECT_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TEST_ROOT="$(mktemp -d)"
DIST_DIR="${TEST_ROOT}/dist"

cleanup() {
    rm -rf "${TEST_ROOT}"
}
trap cleanup EXIT

fail() {
    echo "测试失败: $*" >&2
    exit 1
}

for file in package.sh deploy.sh scripts/build/build-jre.sh; do
    [ -f "${PROJECT_ROOT}/${file}" ] || fail "缺少 ${file}"
done

grep -q 'KF_PACKAGE_BASH_REEXEC' "${PROJECT_ROOT}/package.sh" || fail "package.sh 缺少 Bash 兼容切换"
grep -q 'KF_DEPLOY_BASH_REEXEC' "${PROJECT_ROOT}/deploy.sh" || fail "deploy.sh 缺少 Bash 兼容切换"
if grep -Eqi 'python|gunicorn|production_wsgi' "${PROJECT_ROOT}/package.sh" "${PROJECT_ROOT}/deploy.sh"; then
    fail "Java 发布脚本仍包含 Python 或 Gunicorn"
fi

bash "${PROJECT_ROOT}/package.sh" --help | grep -Fq 'v0.3.3-{x86_64|aarch64}' ||
    fail "打包帮助缺少双架构包名"
bash "${PROJECT_ROOT}/deploy.sh" --help | grep -q -- '--port PORT' || fail "部署帮助缺少端口参数"
sh "${PROJECT_ROOT}/package.sh" --help >/dev/null || fail "package.sh 不支持 sh 启动"
sh "${PROJECT_ROOT}/deploy.sh" --help >/dev/null || fail "deploy.sh 不支持 sh 启动"

for arch in x86_64 aarch64; do
    KF_PACKAGE_TEST_MODE=1 KF_TARGET_ARCH="${arch}" KF_DIST_DIR="${DIST_DIR}" \
        bash "${PROJECT_ROOT}/package.sh"
    package="${DIST_DIR}/kubefactory-web-v0.3.3-${arch}.tar.gz"
    [ -f "${package}" ] || fail "未生成 ${arch} 测试包"

    package_list="$(tar -tzf "${package}")"
    prefix="kubefactory-web-v0.3.3-${arch}"
    for expected in \
        "${prefix}/runtime/bin/java" \
        "${prefix}/runtime/.architecture" \
        "${prefix}/app/kubefactory.jar" \
        "${prefix}/web/index.html" \
        "${prefix}/scripts/steps/phase2_k8s_base/29-install-helm.sh" \
        "${prefix}/scripts/verify/phase2_k8s_base/verify-29-install-helm.sh" \
        "${prefix}/scripts/run-step.sh" \
        "${prefix}/scripts/lib/logger.sh" \
        "${prefix}/scripts/steps/" \
        "${prefix}/scripts/steps/phase2_k8s_base/18-recover-k8s-keys.sh" \
        "${prefix}/scripts/lib/phase3.sh" \
        "${prefix}/scripts/lib/managed_config.sh" \
        "${prefix}/scripts/acceptance/v032-cluster-readiness.sh" \
        "${prefix}/scripts/acceptance/redis-sentinel-failover.sh" \
        "${prefix}/scripts/verify/reset/verify-reset-kubernetes-node.sh" \
        "${prefix}/scripts/steps/reset/reset-kubemate-components.sh" \
        "${prefix}/deploy.sh" \
        "${prefix}/VERSION" \
        "${prefix}/ARCHITECTURE" \
        "${prefix}/SHA256SUMS"; do
        grep -Fq "${expected}" <<< "${package_list}" || fail "${arch} 包缺少 ${expected}"
    done
    grep -Fq "${prefix}/kube-media" <<< "${package_list}" && fail "${arch} 包不应包含离线介质目录"
    if grep -Eq "^${prefix}/(tools|templates)/" <<< "${package_list}"; then
        fail "${arch} 包不应包含 tools 或 templates 目录"
    fi
    for removed_cli_file in \
        "${prefix}/scripts/main.sh" \
        "${prefix}/scripts/steps/phase2_k8s_base/11-setup-ssh-login.sh" \
        "${prefix}/scripts/steps/phase2_k8s_base/11b-setup-hostname.sh" \
        "${prefix}/scripts/verify/phase2_k8s_base/verify-11-setup-ssh-login.sh"; do
        if grep -Fq "${removed_cli_file}" <<< "${package_list}"; then
            fail "${arch} 包仍包含已停止支持的 CLI 文件 ${removed_cli_file}"
        fi
    done

    mkdir -p "${TEST_ROOT}/inspect-${arch}"
    tar -xzf "${package}" -C "${TEST_ROOT}/inspect-${arch}"
    release="${TEST_ROOT}/inspect-${arch}/${prefix}"
    [ "$(cat "${release}/ARCHITECTURE")" = "${arch}" ] || fail "包架构文件错误"
    [ "$(cat "${release}/runtime/.architecture")" = "${arch}" ] || fail "运行时架构错误"
    (cd "${release}" && sha256sum -c SHA256SUMS >/dev/null) || fail "包内校验和错误"
done

PACKAGE="${DIST_DIR}/kubefactory-web-v0.3.3-x86_64.tar.gz"
DEPLOY_TEMP_DIR="${TEST_ROOT}/deploy temp"
mkdir -p "${DEPLOY_TEMP_DIR}"
export TMPDIR="${DEPLOY_TEMP_DIR}"
SYSTEMCTL_STUB_DIR="${TEST_ROOT}/bin"
mkdir -p "${SYSTEMCTL_STUB_DIR}"
cat > "${SYSTEMCTL_STUB_DIR}/systemctl" <<'EOF'
#!/bin/bash
echo "测试失败：测试模式调用了 systemctl $*" >&2
exit 99
EOF
chmod 0755 "${SYSTEMCTL_STUB_DIR}/systemctl"
mkdir -p "${TEST_ROOT}/deployment/data"
printf 'keep\n' > "${TEST_ROOT}/deployment/data/keep.txt"
mkdir -p "${TEST_ROOT}/deployment/kube-media"
printf 'keep\n' > "${TEST_ROOT}/deployment/kube-media/keep.txt"
mkdir -p "${TEST_ROOT}/deployment/tools" "${TEST_ROOT}/deployment/templates"
printf 'existing tools\n' > "${TEST_ROOT}/deployment/tools/keep.txt"
printf 'existing templates\n' > "${TEST_ROOT}/deployment/templates/keep.txt"
(
    cd "${TEST_ROOT}/deployment"
    PATH="${SYSTEMCTL_STUB_DIR}:${PATH}" KF_DEPLOY_TEST_MODE=1 \
        bash "${PROJECT_ROOT}/deploy.sh" --port 11001 "${PACKAGE}"
)

[ -z "$(find "${DEPLOY_TEMP_DIR}" -mindepth 1 -print -quit)" ] || fail "成功部署后残留发布包解压目录"
[ -f "${TEST_ROOT}/deployment/data/keep.txt" ] || fail "重复部署删除了 data 目录"
[ -x "${TEST_ROOT}/deployment/app/runtime/bin/java" ] || fail "运行时 Java 不可执行"
[ -f "${TEST_ROOT}/deployment/app/app/kubefactory.jar" ] || fail "未安装 Java JAR"
[ -f "${TEST_ROOT}/deployment/app/web/index.html" ] || fail "未安装前端"
[ "$(cat "${TEST_ROOT}/deployment/tools/keep.txt")" = 'existing tools' ] || fail "部署覆盖了已有 tools"
[ "$(cat "${TEST_ROOT}/deployment/templates/keep.txt")" = 'existing templates' ] || fail "部署覆盖了已有 templates"
[ -f "${TEST_ROOT}/deployment/kube-media/keep.txt" ] || fail "部署覆盖了独立维护的离线介质目录"
[ -d "${TEST_ROOT}/deployment/scripts/steps" ] || fail "未安装步骤脚本"
[ -f "${TEST_ROOT}/deployment/scripts/steps/phase2_k8s_base/18-recover-k8s-keys.sh" ] ||
    fail "未安装 Kubernetes Join 凭据恢复脚本"
[ ! -e "${TEST_ROOT}/deployment/scripts/lib/verify.sh" ] || fail "部署目录不应包含已删除的验证公共库"
[ -f "${TEST_ROOT}/deployment/scripts/lib/managed_config.sh" ] || fail "未安装受管配置公共函数库"
[ -f "${TEST_ROOT}/deployment/scripts/steps/phase2_k8s_base/29-install-helm.sh" ] || fail "未安装 phase2 Helm 脚本"
[ -f "${TEST_ROOT}/deployment/scripts/verify/reset/verify-reset-kubernetes-node.sh" ] ||
    fail "未安装重置验证脚本"

# 新部署目录无需事先存在 tools 或 templates。
mkdir -p "${TEST_ROOT}/fresh-deployment"
(
    cd "${TEST_ROOT}/fresh-deployment"
    PATH="${SYSTEMCTL_STUB_DIR}:${PATH}" KF_DEPLOY_TEST_MODE=1 \
        bash "${PROJECT_ROOT}/deploy.sh" "${PACKAGE}"
)
[ ! -e "${TEST_ROOT}/fresh-deployment/tools" ] || fail "新部署不应创建 tools 目录"
[ ! -e "${TEST_ROOT}/fresh-deployment/templates" ] || fail "新部署不应创建 templates 目录"

SERVICE_FILE="${TEST_ROOT}/deployment/logs/kubefactory-web.service.test"
[ -f "${SERVICE_FILE}" ] || fail "测试 service 文件未生成"
grep -Fq "WorkingDirectory=${TEST_ROOT}/deployment/app" "${SERVICE_FILE}" || fail "工作目录错误"
grep -Fq "Environment=KF_DATA_DIR=${TEST_ROOT}/deployment/data" "${SERVICE_FILE}" || fail "数据目录错误"
grep -Fq "Environment=KF_LOG_DIR=${TEST_ROOT}/deployment/logs" "${SERVICE_FILE}" || fail "日志目录错误"
grep -Fq "Environment=KF_WEB_DIR=${TEST_ROOT}/deployment/app/web" "${SERVICE_FILE}" || fail "前端目录错误"
grep -Fq "Environment=KF_APP_DIR=${TEST_ROOT}/deployment" "${SERVICE_FILE}" || fail "应用目录错误"
grep -Fq -- "--server.port=11001" "${SERVICE_FILE}" || fail "自定义端口错误"
grep -Fq -- "--kubefactory.project-dir=${TEST_ROOT}/deployment" "${SERVICE_FILE}" || fail "项目目录错误"
grep -Fq '/runtime/bin/java -jar ' "${SERVICE_FILE}" || fail "服务未使用包内 Java"

if KF_DEPLOY_TEST_MODE=1 KF_TEST_HOST_ARCH=aarch64 bash "${PROJECT_ROOT}/deploy.sh" "${PACKAGE}" \
    >"${TEST_ROOT}/mismatch.log" 2>&1; then
    fail "部署脚本未拒绝架构不匹配的发布包"
fi
grep -q '架构不匹配' "${TEST_ROOT}/mismatch.log" || fail "架构不匹配错误不清晰"
[ -z "$(find "${DEPLOY_TEMP_DIR}" -mindepth 1 -print -quit)" ] || fail "发布包校验失败后残留解压目录"

head -c 128 "${PACKAGE}" > "${TEST_ROOT}/truncated.tar.gz"
if (
    cd "${TEST_ROOT}/deployment"
    KF_DEPLOY_TEST_MODE=1 bash "${PROJECT_ROOT}/deploy.sh" "${TEST_ROOT}/truncated.tar.gz"
) >"${TEST_ROOT}/truncated.log" 2>&1; then
    fail "部署脚本未拒绝截断的发布包"
fi
[ -z "$(find "${DEPLOY_TEMP_DIR}" -mindepth 1 -print -quit)" ] || fail "发布包解压失败后残留临时目录"

mkdir -p "${TEST_ROOT}/tampered"
tar -xzf "${PACKAGE}" -C "${TEST_ROOT}/tampered"
printf 'tampered\n' >> "${TEST_ROOT}/tampered/kubefactory-web-v0.3.3-x86_64/app/kubefactory.jar"
tar -czf "${TEST_ROOT}/tampered.tar.gz" -C "${TEST_ROOT}/tampered" \
    kubefactory-web-v0.3.3-x86_64
if ! (
    cd "${TEST_ROOT}/deployment"
    KF_DEPLOY_TEST_MODE=1 bash "${PROJECT_ROOT}/deploy.sh" "${TEST_ROOT}/tampered.tar.gz"
) >"${TEST_ROOT}/tampered.log" 2>&1; then
    fail "部署脚本仍拒绝文件内容与校验和不一致的发布包"
fi
cmp "${TEST_ROOT}/tampered/kubefactory-web-v0.3.3-x86_64/app/kubefactory.jar" \
    "${TEST_ROOT}/deployment/app/app/kubefactory.jar" || fail "未部署修改后的文件"

rm "${TEST_ROOT}/tampered/kubefactory-web-v0.3.3-x86_64/SHA256SUMS"
tar -czf "${TEST_ROOT}/without-checksums.tar.gz" -C "${TEST_ROOT}/tampered" \
    kubefactory-web-v0.3.3-x86_64
if ! (
    cd "${TEST_ROOT}/deployment"
    KF_DEPLOY_TEST_MODE=1 bash "${PROJECT_ROOT}/deploy.sh" "${TEST_ROOT}/without-checksums.tar.gz"
) >"${TEST_ROOT}/without-checksums.log" 2>&1; then
    fail "部署脚本仍要求发布包包含 SHA256SUMS"
fi

mkdir -p "${TEST_ROOT}/missing-verifier"
tar -xzf "${PACKAGE}" -C "${TEST_ROOT}/missing-verifier"
release="${TEST_ROOT}/missing-verifier/kubefactory-web-v0.3.3-x86_64"
rm -f "${release}/scripts/verify/reset/verify-reset-kubernetes-node.sh"
(cd "${release}" && find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS)
tar -czf "${TEST_ROOT}/missing-verifier.tar.gz" -C "${TEST_ROOT}/missing-verifier" \
    kubefactory-web-v0.3.3-x86_64
if (
    cd "${TEST_ROOT}/deployment"
    KF_DEPLOY_TEST_MODE=1 bash "${PROJECT_ROOT}/deploy.sh" "${TEST_ROOT}/missing-verifier.tar.gz"
) >"${TEST_ROOT}/missing-verifier.log" 2>&1; then
    fail "部署脚本未拒绝缺少重置验证脚本的发布包"
fi
grep -Fq '发布包缺少: scripts/verify/reset/verify-reset-kubernetes-node.sh' \
    "${TEST_ROOT}/missing-verifier.log" || fail "缺少重置验证脚本的错误不清晰"
[ -z "$(find "${DEPLOY_TEMP_DIR}" -mindepth 1 -print -quit)" ] || fail "发布包缺少必要文件时残留解压目录"

mkdir -p "${TEST_ROOT}/missing-helm"
tar -xzf "${PACKAGE}" -C "${TEST_ROOT}/missing-helm"
release="${TEST_ROOT}/missing-helm/kubefactory-web-v0.3.3-x86_64"
rm -f "${release}/scripts/steps/phase2_k8s_base/29-install-helm.sh"
(cd "${release}" && find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS)
tar -czf "${TEST_ROOT}/missing-helm.tar.gz" -C "${TEST_ROOT}/missing-helm" \
    kubefactory-web-v0.3.3-x86_64
if (
    cd "${TEST_ROOT}/deployment"
    KF_DEPLOY_TEST_MODE=1 bash "${PROJECT_ROOT}/deploy.sh" "${TEST_ROOT}/missing-helm.tar.gz"
) >"${TEST_ROOT}/missing-helm.log" 2>&1; then
    fail "部署脚本未拒绝缺少 Helm 安装脚本的发布包"
fi
grep -Fq '发布包缺少: scripts/steps/phase2_k8s_base/29-install-helm.sh' "${TEST_ROOT}/missing-helm.log" ||
    fail "缺少 Helm 安装脚本的错误不清晰"

mkdir -p "${TEST_ROOT}/unsafe-link"
tar -xzf "${PACKAGE}" -C "${TEST_ROOT}/unsafe-link"
mkdir -p "${TEST_ROOT}/unsafe-link/kubefactory-web-v0.3.3-x86_64/web"
if ln -s /etc/passwd "${TEST_ROOT}/unsafe-link/kubefactory-web-v0.3.3-x86_64/web/outside-link" 2>/dev/null; then
    tar -czf "${TEST_ROOT}/unsafe-link.tar.gz" -C "${TEST_ROOT}/unsafe-link" \
        kubefactory-web-v0.3.3-x86_64
    if (
        cd "${TEST_ROOT}/deployment"
        KF_DEPLOY_TEST_MODE=1 bash "${PROJECT_ROOT}/deploy.sh" "${TEST_ROOT}/unsafe-link.tar.gz"
    ) >"${TEST_ROOT}/unsafe-link.log" 2>&1; then
        fail "部署脚本未拒绝指向发布目录外的符号链接"
    fi
    grep -q '发布包包含越界符号链接' "${TEST_ROOT}/unsafe-link.log" ||
        fail "越界符号链接错误不清晰"
else
    echo "当前环境不支持创建符号链接，跳过越界符号链接构造测试"
fi

if [ "$(id -u)" -ne 0 ]; then
    echo "Current account is not root; production runtime rejection assertion is skipped"
    exit 0
fi

mkdir -p "${TEST_ROOT}/production-rejection"
if (
    cd "${TEST_ROOT}/production-rejection"
    bash "${PROJECT_ROOT}/deploy.sh" "${PACKAGE}"
) >"${TEST_ROOT}/test-runtime.log" 2>&1; then
    fail "部署脚本允许测试运行时进入生产"
fi
grep -q '测试运行时不能用于生产部署' "${TEST_ROOT}/test-runtime.log" ||
    fail "测试运行时拒绝错误不清晰"

echo "Java Web 双架构打包部署脚本测试通过"
