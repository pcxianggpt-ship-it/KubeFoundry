#!/bin/bash

#===============================================================================
# 脚本名称：test_yum_repo_whitelist.sh
# 功能：验证节点选源、离线依赖失败诊断和其他仓库保护
# 作者：KubeFactory Team
# 版本：0.3.3
#===============================================================================

set -euo pipefail
PROJECT_ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
STEPS="${PROJECT_ROOT}/scripts/steps/phase2_k8s_base"
TEST_ROOT=$(mktemp -d)
trap 'rm -rf -- "${TEST_ROOT}"' EXIT
export PATH="${TEST_ROOT}:${PATH}"
export LOG_FILE="${TEST_ROOT}/install.log" CALLS_FILE="${TEST_ROOT}/calls"
export KF_PRIMARY_CONTROL_IP=192.0.2.1
export KF_YUM_LOCAL_REPO_CONFIG="${TEST_ROOT}/k8s.repo"
export KF_YUM_HTTP_REPO_CONFIG="${TEST_ROOT}/k8s-http.repo"

fail() { printf 'FAIL: %s\n' "$*" >&2; exit 1; }

# 两份配置同时存在时也只能按节点身份选择，不能回退到另一仓库。
printf '%s\n' '# Managed by KubeFactory v0.3.2' '[k8s-yum]' > "${KF_YUM_LOCAL_REPO_CONFIG}"
printf '%s\n' '# Managed by KubeFactory v0.3.2' '[k8s-repo]' > "${KF_YUM_HTTP_REPO_CONFIG}"
cat > "${TEST_ROOT}/yum" <<'EOF'
#!/bin/bash
printf 'yum %s\n' "$*" >> "${CALLS_FILE}"
if [ "${!#}" = "${FAIL_PACKAGE:-}" ]; then
    echo 'nothing provides ethtool needed by kubelet' >&2
    exit 1
fi
EOF
cat > "${TEST_ROOT}/systemctl" <<'EOF'
#!/bin/bash
printf 'systemctl %s\n' "$*" >> "${CALLS_FILE}"
EOF
chmod +x "${TEST_ROOT}/yum" "${TEST_ROOT}/systemctl"

run_step() {
    : > "${CALLS_FILE}"
    KF_NODE_IP="$1" bash -c 'source "$1"; source "$2"' _ \
        "${PROJECT_ROOT}/scripts/lib/logger.sh" "${STEPS}/13-install-k8s-deps.sh" \
        > "${TEST_ROOT}/output" 2>&1
}

for node in 192.0.2.1 192.0.2.2; do
    repo=k8s-repo
    if [ "${node}" = "${KF_PRIMARY_CONTROL_IP}" ]; then repo=k8s-yum; fi
    run_step "${node}" || { cat "${TEST_ROOT}/output"; fail "${node} 安装失败"; }
    {
        for pkg in cri-tools kubeadm kubectl kubelet kubernetes-cni nfs-utils; do
            printf 'yum -y --disablerepo=* --enablerepo=%s install %s\n' "${repo}" "${pkg}"
        done
        printf 'systemctl enable kubelet\n'
    } > "${TEST_ROOT}/expected"
    diff -u "${TEST_ROOT}/expected" "${CALLS_FILE}" || fail "${node} 使用了非预期的仓库或软件包"
done

if FAIL_PACKAGE=kubelet run_step 192.0.2.2; then fail "缺少依赖时安装未失败"; fi
grep -Fq 'nothing provides ethtool' "${TEST_ROOT}/output" || fail "丢失 YUM 原始错误"
grep -Fq -- "--enablerepo='k8s-repo' list --showduplicates kubelet" "${LOG_FILE}" || fail "排查命令未限定仓库"
if grep -Fq 'systemctl' "${CALLS_FILE}"; then fail "安装失败后仍启用了 kubelet"; fi
if grep -Fv -- '--disablerepo=* --enablerepo=k8s-repo ' "${CALLS_FILE}"; then fail "缺包后访问其他仓库"; fi

if run_step ''; then fail "缺少节点 IP 仍执行安装"; fi
[ ! -s "${CALLS_FILE}" ] || fail "节点身份不明确时调用了 YUM"
if KF_PRIMARY_CONTROL_IP='' run_step 192.0.2.2; then fail "缺少主控制节点 IP 仍执行安装"; fi
[ ! -s "${CALLS_FILE}" ] || fail "主控制节点不明确时调用了 YUM"
rm "${KF_YUM_LOCAL_REPO_CONFIG}"
if run_step 192.0.2.1; then fail "缺少本地仓库仍执行安装"; fi
[ ! -s "${CALLS_FILE}" ] || fail "本地仓库缺失时回退到其他源"
printf '[k8s-repo]\n' > "${KF_YUM_HTTP_REPO_CONFIG}"
if run_step 192.0.2.2; then fail "使用了非受管 HTTP 仓库"; fi
[ ! -s "${CALLS_FILE}" ] || fail "仓库归属不明确时调用了 YUM"

grep -Fq "yum -y --disablerepo='*' remove podman containerd" "${STEPS}/15-environment-config.sh" \
    || fail "移除冲突软件包未禁用仓库"
if grep -En 'yum .*clean (all|metadata)' "${STEPS}"/{10-setup-yum-source,12-setup-k8s-repo}.sh \
    "${PROJECT_ROOT}/scripts/steps/reset/reset-kubernetes-node.sh"; then
    fail "部署或重置不应清理系统仓库缓存"
fi
printf 'YUM 白名单测试通过\n'

# 可选的真实介质测试。仅在临时安装根目录中做事务测试，不安装或运行 RPM。
for archive in "$@"; do
    case "${archive##*/}" in
        k8srepo_kylinos_sp3_amd64.tar.gz) arch=x86_64 ;;
        k8srepo_kylinos_sp3_arm64.tar.gz) arch=aarch64 ;;
        *) fail "离线源文件名与 repo_source 不匹配: ${archive}" ;;
    esac
    sandbox=$(mktemp -d "${TEST_ROOT}/${arch}.XXXXXX")
    mkdir -p "${sandbox}"/{root,repos,www/html}
    tar -zxf "${archive}" -C "${sandbox}/www/html"
    repo_root="${sandbox}/www/html/repo"
    [ -s "${repo_root}/repodata/repomd.xml" ] || fail "缺少步骤 10 所需的仓库元数据"
    rpmkeys --checksig --nosignature "${repo_root}"/Packages/*.rpm > "${sandbox}/digests" \
        || { cat "${sandbox}/digests"; fail "RPM 摘要校验失败"; }
    rpm -qp --nosignature --qf '%{ARCH}\n' "${repo_root}"/Packages/*.rpm > "${sandbox}/arch"
    if grep -Ev "^(${arch}|noarch)$" "${sandbox}/arch"; then fail "混入错误架构的 RPM"; fi
    printf '[local]\nname=Missing CD\nbaseurl=file://%s/missing\nenabled=1\nskip_if_unavailable=0\n' \
        "${sandbox}" > "${sandbox}/repos/os_local.repo"
    options=(--installroot="${sandbox}/root" --forcearch="${arch}" --releasever=10
        --setopt=reposdir="${sandbox}/repos" --setopt=module_platform_id=platform:ky10
        --repofrompath=k8s-yum,"file://${repo_root}" --disablerepo='*' --enablerepo=k8s-yum)
    dnf "${options[@]}" repoclosure --check k8s-yum
    mapfile -t packages < <(grep -Ev '^(#|$)' "${PROJECT_ROOT}/kube-media/yum-required-packages.txt")
    dnf "${options[@]}" -y --nogpgcheck --setopt=tsflags=test install "${packages[@]}" \
        > "${sandbox}/transaction.log" 2>&1 \
        || { cat "${sandbox}/transaction.log"; fail "${arch} 离线安装事务测试失败"; }
    printf '%s 仓库依赖及事务测试通过，共 %s 个 RPM\n' "${arch}" "$(wc -l < "${sandbox}/arch")"
done
