#!/bin/bash

#===============================================================================
# 脚本名称：run_all.sh
# 功能：执行 KubeFactory 全部确定性 Bash 单元与静态回归测试
# 作者：KubeFactory Team
# 版本：1.0.0
#===============================================================================

set -o errexit -o nounset -o pipefail

project_root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
tests=(
    test_acceptance_scripts.sh
    test_containerd_root_config.sh
    test_buildkit_registry_config.sh
    test_environment_sysctl.sh
    test_etcd_backup.sh
    test_etcd_restore.sh
    test_etcd_import.sh
    test_fixed_api_server_port.sh
    test_jre_target_jdk.sh
    test_managed_config_ownership.sh
    test_brand_compatibility.sh
    test_helm_brand_compatibility.sh
    test_helm_release_label_migration.sh
    test_package_frontend_isolation.sh
    test_phase2_coredns_affinity.sh
    test_phase3_common.sh
    test_phase3_kubemate.sh
    test_phase3_nfs.sh
    test_phase3_prometheus.sh
    test_phase3_storage_observability.sh
    test_phase3_traefik.sh
    test_redis_sentinel.sh
    test_reset_component_cleanup.sh
    test_reset_containers.sh
    test_standalone_step.sh
    test_external_registries.sh
    test_external_registry_auth.sh
    test_component_lifecycle.sh
    test_verify_contract.sh
    test_web_package_deploy.sh
    test_deploy_access_address.sh
    test_yum_repo_permissions.sh
)

for test_script in "${tests[@]}"; do
    printf '[TEST] %s\n' "${test_script}"
    bash "${project_root}/scripts/tests/${test_script}"
done

printf '[SUCCESS] 全部 Bash 单元与静态回归测试通过（%s 项）\n' "${#tests[@]}"
