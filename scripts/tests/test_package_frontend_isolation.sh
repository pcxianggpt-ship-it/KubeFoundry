#!/bin/bash

set -euo pipefail

PROJECT_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
PACKAGE_SCRIPT="${KF_PACKAGE_SCRIPT_UNDER_TEST:-${PROJECT_ROOT}/package.sh}"

grep -Fq 'BACKEND_BUILD_ROOT="$(mktemp -d)"' "${PACKAGE_SCRIPT}"
grep -Fq "tar --exclude='./target'" "${PACKAGE_SCRIPT}"
grep -Fq 'cp -a "${PROJECT_ROOT}/scripts/steps" "${backend_project_dir}/scripts/steps"' "${PACKAGE_SCRIPT}"
grep -Fq 'cp -a "${PROJECT_ROOT}/scripts/verify" "${backend_project_dir}/scripts/verify"' "${PACKAGE_SCRIPT}"
grep -Fq 'cd "${backend_build_dir}" && mvn -q "${maven_args[@]}"' "${PACKAGE_SCRIPT}"
grep -Fq 'cp "${backend_build_dir}/target/kubefactory-backend-0.3.3.jar"' "${PACKAGE_SCRIPT}"
grep -Fq 'FRONTEND_BUILD_ROOT="$(mktemp -d)"' "${PACKAGE_SCRIPT}"
grep -Fq "tar --exclude='./node_modules' --exclude='./dist' -cf - ." "${PACKAGE_SCRIPT}"
grep -Fq 'cd "${frontend_build_dir}" && npm "${npm_ci_args[@]}" && npm test && npm run build' "${PACKAGE_SCRIPT}"
grep -Fq 'cp -a "${frontend_build_dir}/dist/." "${release_dir}/web/"' "${PACKAGE_SCRIPT}"

TEST_ROOT="$(mktemp -d)"
# 加载实际打包逻辑，使用桩工具检查构建目录，不运行耗时的应用编译。
sed '/^main "\$@"$/d' "${PACKAGE_SCRIPT}" > "${TEST_ROOT}/package-functions.sh"
umask 000
KF_PACKAGE_BASH_REEXEC=1 source "${TEST_ROOT}/package-functions.sh"
trap 'cleanup; rm -rf "${TEST_ROOT}"' EXIT

PROJECT_ROOT="${TEST_ROOT}/source"
TEST_MODE=0
USE_PREBUILT=0
BUILD_OFFLINE=0
unset KF_JAVA_HOME
mkdir -p "${PROJECT_ROOT}/web/backend-java/src" "${PROJECT_ROOT}/web/backend-java/target" \
    "${PROJECT_ROOT}/web/backend-java/data" "${PROJECT_ROOT}/web/backend-java/logs" \
    "${PROJECT_ROOT}/web/frontend/node_modules" "${PROJECT_ROOT}/web/frontend/dist" \
    "${PROJECT_ROOT}/scripts/steps" "${PROJECT_ROOT}/scripts/verify" \
    "${PROJECT_ROOT}/scripts/lib" "${TEST_ROOT}/bin"
printf 'backend source\n' > "${PROJECT_ROOT}/web/backend-java/src/source.txt"
printf 'keep target\n' > "${PROJECT_ROOT}/web/backend-java/target/keep.txt"
printf 'keep runtime data\n' > "${PROJECT_ROOT}/web/backend-java/data/keep.txt"
printf 'keep runtime logs\n' > "${PROJECT_ROOT}/web/backend-java/logs/keep.txt"
printf 'keep modules\n' > "${PROJECT_ROOT}/web/frontend/node_modules/keep.txt"
printf 'keep dist\n' > "${PROJECT_ROOT}/web/frontend/dist/keep.txt"
printf 'managed config\n' > "${PROJECT_ROOT}/scripts/lib/managed_config.sh"
chmod -R 0777 "${PROJECT_ROOT}/web"

cat > "${TEST_ROOT}/bin/mvn" <<'EOF'
#!/bin/bash
set -euo pipefail
[ "$*" = '-q clean test package' ]
[ "$PWD" != "${MOCK_SOURCE_ROOT}/web/backend-java" ]
[ ! -e target ]
if [ -e data ] || [ -e logs ]; then
    echo '构建副本中混入运行时 data 或 logs 目录' >&2
    exit 1
fi
[ -f src/source.txt ]
[ -d ../../scripts/steps ]
[ -d ../../scripts/verify ]
[ -f ../../scripts/lib/managed_config.sh ]
for directory in . .. ../.. src; do
    mode="$(stat -c '%a' "${directory}")"
    if (( (8#${mode} & 0022) != 0 )); then
        echo "构建目录继承了不安全的写权限: ${directory} ${mode}" >&2
        exit 1
    fi
    [ "$(stat -c '%u' "${directory}")" = "$(id -u)" ]
done
mkdir target
printf 'built jar\n' > target/kubefactory-backend-0.3.3.jar
EOF
cat > "${TEST_ROOT}/bin/npm" <<'EOF'
#!/bin/bash
set -euo pipefail
[ "$PWD" != "${MOCK_SOURCE_ROOT}/web/frontend" ]
case "$*" in
    ci)
        [ ! -e node_modules ]
        [ ! -e dist ]
        mode="$(stat -c '%a' .)"
        (( (8#${mode} & 0022) == 0 ))
        mkdir node_modules
        ;;
    test) touch tests-passed ;;
    'run build')
        [ -f tests-passed ]
        mkdir dist
        printf 'built frontend\n' > dist/index.html
        ;;
    *) exit 1 ;;
esac
EOF
chmod 0755 "${TEST_ROOT}/bin/"*
export PATH="${TEST_ROOT}/bin:${PATH}"
export MOCK_SOURCE_ROOT="${PROJECT_ROOT}"
build_application "${TEST_ROOT}/release"
[ "$(cat "${TEST_ROOT}/release/app/kubefactory.jar")" = 'built jar' ]
[ "$(cat "${TEST_ROOT}/release/web/index.html")" = 'built frontend' ]
[ "$(stat -c '%a' "${PROJECT_ROOT}/web/backend-java")" = 777 ]
[ "$(cat "${PROJECT_ROOT}/web/backend-java/target/keep.txt")" = 'keep target' ]
[ "$(cat "${PROJECT_ROOT}/web/backend-java/data/keep.txt")" = 'keep runtime data' ]
[ "$(cat "${PROJECT_ROOT}/web/backend-java/logs/keep.txt")" = 'keep runtime logs' ]
[ "$(cat "${PROJECT_ROOT}/web/frontend/node_modules/keep.txt")" = 'keep modules' ]
[ "$(cat "${PROJECT_ROOT}/web/frontend/dist/keep.txt")" = 'keep dist' ]

echo "前后端构建隔离、WSL 权限及源码产物保留测试通过"
