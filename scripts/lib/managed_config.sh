#!/bin/bash

#===============================================================================
# 脚本名称：managed_config.sh
# 功能：管理 KubeFactory 标记块和需整体替换的系统配置
# 作者：KubeFactory Team
# 版本：1.0.0
#===============================================================================

KF_MANAGED_STATE_DIR="${KF_MANAGED_STATE_DIR:-/var/lib/kubefactory/managed-config}"
# 沿用旧清单及原始文件基线，避免改名后把已受管文件当成首次安装。
if [ "${KF_MANAGED_STATE_DIR}" = /var/lib/kubefactory/managed-config ] \
    && { [ -e /var/lib/kubefoundry/managed-config ] || [ -L /var/lib/kubefoundry/managed-config ]; }; then
    if [ -e "${KF_MANAGED_STATE_DIR}" ] || [ -L "${KF_MANAGED_STATE_DIR}" ]; then
        printf '[ERROR] 新旧受管配置目录同时存在，请先核对原始基线\n' >&2
        return 1
    fi
    KF_MANAGED_STATE_DIR=/var/lib/kubefoundry/managed-config
fi
KF_MANAGED_MANIFEST="${KF_MANAGED_STATE_DIR}/manifest.tsv"

_kf_validate_text() {
    case "$1" in
        *$'\n'*|*$'\r'*|*$'\t'*) return 1 ;;
    esac
}

_kf_validate_target() {
    local target="$1"
    [ "${target#/}" != "${target}" ] || return 1
    _kf_validate_text "${target}" || return 1
    [ ! -L "${target}" ] || return 1
}

_kf_validate_key() {
    [[ "$1" =~ ^[a-z0-9][a-z0-9._-]*$ ]]
}

kf_sha256() {
    sha256sum "$1" | awk '{print $1}'
}

kf_require_owned_or_absent() {
    local target="$1" marker="${2:-# Managed by KubeFactory v0.3.2}"
    _kf_validate_target "${target}" || return 1
    [ ! -e "${target}" ] && return 0
    [ -f "${target}" ] || return 1
    local actual
    actual="$(head -n 1 "${target}")"
    [ "${actual}" = "${marker}" ] || [ "${actual}" = "${marker//KubeFactory/KubeFoundry}" ]
}

kf_prepare_state_directory() {
    [ ! -L "${KF_MANAGED_STATE_DIR}" ] || return 1
    mkdir -p "${KF_MANAGED_STATE_DIR}/baseline"
    chmod 0700 "${KF_MANAGED_STATE_DIR}" "${KF_MANAGED_STATE_DIR}/baseline"
    if [ ! -e "${KF_MANAGED_MANIFEST}" ]; then
        : > "${KF_MANAGED_MANIFEST}"
    fi
    [ -f "${KF_MANAGED_MANIFEST}" ] && [ ! -L "${KF_MANAGED_MANIFEST}" ] || return 1
    chmod 0600 "${KF_MANAGED_MANIFEST}"
}

_kf_manifest_line() {
    local key="$1"
    awk -F '\t' -v key="${key}" '$1 == key { print; found = 1 } END { exit(found ? 0 : 1) }' \
        "${KF_MANAGED_MANIFEST}"
}

kf_prepare_replacement() {
    local target="$1" key="$2" expected="${3:-}" line original backup managed current
    local original_mode original_uid original_gid
    _kf_validate_target "${target}" || return 1
    _kf_validate_key "${key}" || return 1
    kf_prepare_state_directory || return 1

    if line="$(_kf_manifest_line "${key}")"; then
        IFS=$'\t' read -r _ recorded_target original backup managed \
            original_mode original_uid original_gid <<< "${line}"
        [ "${recorded_target}" = "${target}" ] || return 1
        if [ "${managed}" = "PENDING" ]; then
            [ "${original}" = "ABSENT" ] && [ ! -e "${target}" ] && return 0
            [ -f "${target}" ] || return 1
            current="$(kf_sha256 "${target}")"
            [ "${current}" = "${original}" ] && return 0
            [ -n "${expected}" ] && [ "${current}" = "${expected}" ] && return 0
            return 1
        fi
        [ -f "${target}" ] || return 1
        current="$(kf_sha256 "${target}")"
        [ "${current}" = "${managed}" ] || return 1
        return 0
    fi

    if awk -F '\t' -v target="${target}" '$2 == target { found = 1 } END { exit(found ? 0 : 1) }' \
        "${KF_MANAGED_MANIFEST}"; then
        return 1
    fi

    backup="-"
    original_mode="-"
    original_uid="-"
    original_gid="-"
    if [ -e "${target}" ]; then
        [ -f "${target}" ] || return 1
        original="$(kf_sha256 "${target}")"
        backup="${KF_MANAGED_STATE_DIR}/baseline/${key}"
        original_mode="$(stat -c '%a' "${target}")"
        original_uid="$(stat -c '%u' "${target}")"
        original_gid="$(stat -c '%g' "${target}")"
        [ ! -e "${backup}" ] && [ ! -L "${backup}" ] || return 1
        install -m 0600 "${target}" "${backup}"
    else
        original="ABSENT"
    fi
    printf '%s\t%s\t%s\t%s\tPENDING\t%s\t%s\t%s\n' \
        "${key}" "${target}" "${original}" "${backup}" \
        "${original_mode}" "${original_uid}" "${original_gid}" >> "${KF_MANAGED_MANIFEST}"
    chmod 0600 "${KF_MANAGED_MANIFEST}"
}

kf_record_managed_checksum() {
    local target="$1" key="$2" checksum temporary
    _kf_validate_target "${target}" || return 1
    _kf_validate_key "${key}" || return 1
    [ -f "${target}" ] || return 1
    checksum="$(kf_sha256 "${target}")"
    temporary="${KF_MANAGED_MANIFEST}.tmp.$$"
    awk -F '\t' -v OFS='\t' -v key="${key}" -v target="${target}" -v checksum="${checksum}" '
        $1 == key && $2 == target { $5 = checksum; found = 1 }
        { print }
        END { if (!found) exit 1 }
    ' "${KF_MANAGED_MANIFEST}" > "${temporary}" || { rm -f "${temporary}"; return 1; }
    chmod 0600 "${temporary}"
    mv -f "${temporary}" "${KF_MANAGED_MANIFEST}"
}

kf_install_replacement() {
    local source="$1" target="$2" key="$3" mode="${4:-0644}" directory temporary expected
    [ -f "${source}" ] && [ ! -L "${source}" ] || return 1
    expected="$(kf_sha256 "${source}")"
    kf_prepare_replacement "${target}" "${key}" "${expected}" || return 1
    directory="$(dirname "${target}")"
    mkdir -p "${directory}"
    temporary="${directory}/.kubefactory-${key}.$$"
    install -m "${mode}" "${source}" "${temporary}" || return 1
    mv -f "${temporary}" "${target}" || { rm -f "${temporary}"; return 1; }
    kf_record_managed_checksum "${target}" "${key}"
}

kf_replace_managed_block() {
    local target="$1" begin="$2" end="$3" content="$4"
    local directory temporary mode owner group
    _kf_validate_target "${target}" || return 1
    [ -f "${content}" ] && [ ! -L "${content}" ] || return 1
    _kf_validate_text "${begin}" && _kf_validate_text "${end}" || return 1
    directory="$(dirname "${target}")"
    mkdir -p "${directory}"
    [ -e "${target}" ] || : > "${target}"
    [ -f "${target}" ] || return 1
    temporary="${directory}/.kubefactory-block.$$"
    # 兼容旧品牌块；重复或不完整的标记必须拒绝，不修改用户的其他内容。
    awk -v begin="${begin}" -v end="${end}" '
        { line = $0; gsub(/KubeFoundry/, "KubeFactory", line) }
        line == begin { if (inside || ++blocks > 1) { invalid = 1; exit 1 }; inside = 1; next }
        line == end { if (!inside) { invalid = 1; exit 1 }; inside = 0; next }
        !inside { print }
        END { if (inside || invalid) exit 1 }
    ' "${target}" > "${temporary}" || { rm -f "${temporary}"; return 1; }
    {
        printf '%s\n' "${begin}"
        cat "${content}"
        printf '%s\n' "${end}"
    } >> "${temporary}"
    mode="$(stat -c '%a' "${target}")"
    owner="$(stat -c '%u' "${target}")"
    group="$(stat -c '%g' "${target}")"
    chmod "${mode}" "${temporary}"
    chown "${owner}:${group}" "${temporary}"
    mv -f "${temporary}" "${target}"
}

# 检查目标挂载点的持久化归属，区分管理员条目和平台受管条目。
kf_nfs_fstab_state() {
    local file="$1" source="$2" target="$3" begin="$4" end="$5"
    _kf_validate_target "${file}" || return 1
    if [ ! -e "${file}" ]; then
        printf 'needs-entry\n'
        return 0
    fi
    [ -f "${file}" ] && [ -r "${file}" ] || return 1
    awk -v begin="${begin}" -v end="${end}" -v source="${source}" -v target="${target}" '
        BEGIN { sub(/\/+$/, "", target) }
        { marker = $0; gsub(/KubeFoundry/, "KubeFactory", marker) }
        marker == begin { if (inside || ++blocks > 1) invalid = 1; inside = 1; next }
        marker == end { if (!inside) invalid = 1; inside = 0; next }
        NF && $1 !~ /^#/ {
            mount_path = $2
            sub(/\/+$/, "", mount_path)
            same = $1 == source && mount_path == target && ($3 == "nfs" || $3 == "nfs4")
            if (inside) {
                managed++
                if (same) matched++
            } else if (NF >= 2 && mount_path == target) {
                manual++
                if (!same || manual > 1 || NF < 4) conflict = 1
                manual_type = $3
                manual_options = $4
            }
        }
        END {
            if (invalid || inside) exit 1
            if (conflict) print "conflict"
            else if (manual) print (managed ? "remove-managed" : "ready-manual"), manual_type, manual_options
            else if (managed == 1 && matched == 1) print "ready"
            else print "needs-entry"
        }
    ' "${file}"
}

# 旧格式为 origin<TAB>skip_verify；认证项追加<TAB>true，不包含凭据。
kf_validate_external_registries() {
    local builtin_ip="${1:-}" builtin_port="${2:-5000}" line address skip_verify auth_enabled extra
    local authority host port label ipv6 group count compressed
    local -a groups=() labels=()
    local -A seen=()
    KF_EXTERNAL_REGISTRY_ADDRESSES=()
    KF_EXTERNAL_REGISTRY_AUTHORITIES=()
    KF_EXTERNAL_REGISTRY_SKIP_VERIFY=()
    KF_EXTERNAL_REGISTRY_AUTH_ENABLED=()
    KF_EXTERNAL_REGISTRY_COUNT=0
    [ -n "${KF_EXTERNAL_REGISTRIES:-}" ] || return 0
    while IFS= read -r line; do
        [[ "${line}" == *$'\t'* && "${line}" != *$'\r'* ]] || return 1
        IFS=$'\t' read -r address skip_verify auth_enabled extra <<< "${line}"
        if [ "${line}" = "${address}"$'\t'"${skip_verify}" ]; then
            auth_enabled=false
        else
            [ "${line}" = "${address}"$'\t'"${skip_verify}"$'\t'"${auth_enabled}" ] || return 1
            [[ "${auth_enabled}" = true || "${auth_enabled}" = false ]] || return 1
        fi
        [[ "${skip_verify}" = true || "${skip_verify}" = false ]] || return 1
        [[ "${address}" =~ ^https?:// ]] || return 1
        authority="${address#*://}"
        [[ "${authority}" =~ ^(\[[0-9a-f:]+\]|[a-z0-9][a-z0-9.-]*)(:([0-9]{1,5}))?$ ]] || return 1
        host="${BASH_REMATCH[1]}"
        port="${BASH_REMATCH[3]:-}"
        if [ -n "${port}" ]; then
            (( 10#${port} >= 1 && 10#${port} <= 65535 )) || return 1
            [ "${port}" = "$((10#${port}))" ] || return 1
        fi
        if [[ "${host}" = \[* ]]; then
            ipv6="${host:1:${#host}-2}"
            [[ "${ipv6}" == *:* && "${ipv6}" != *:::* ]] || return 1
            [[ "${ipv6}" != :* || "${ipv6}" = ::* ]] || return 1
            [[ "${ipv6}" != *: || "${ipv6}" = *:: ]] || return 1
            compressed=0
            if [[ "${ipv6}" == *::* ]]; then
                compressed=1
                [[ "${ipv6#*::}" != *::* ]] || return 1
            else
                [[ "${ipv6}" != :* && "${ipv6}" != *: ]] || return 1
            fi
            count=0
            IFS=: read -ra groups <<< "${ipv6}"
            for group in "${groups[@]}"; do
                [ -n "${group}" ] || continue
                [[ "${group}" =~ ^[0-9a-f]{1,4}$ ]] || return 1
                count=$((count + 1))
            done
            if [ "${compressed}" -eq 1 ]; then [ "${count}" -lt 8 ] || return 1
            else [ "${count}" -eq 8 ] || return 1; fi
        else
            [ "${#host}" -le 253 ] && [[ "${host}" != *. && "${host}" != *..* ]] || return 1
            IFS=. read -ra labels <<< "${host}"
            for label in "${labels[@]}"; do
                [ "${#label}" -le 63 ] && [[ "${label}" != -* && "${label}" != *- ]] || return 1
            done
            if [[ "${host}" =~ ^[0-9.]+$ ]]; then
                [ "${#labels[@]}" -eq 4 ] || return 1
                for label in "${labels[@]}"; do
                    [ "${#label}" -le 3 ] && (( 10#${label} <= 255 )) || return 1
                    [ "${label}" = "$((10#${label}))" ] || return 1
                done
            fi
        fi
        [[ "${address}" != http://* || "${skip_verify}" = false ]] || return 1
        [[ "${authority}" != "${builtin_ip}:${builtin_port}" && "${authority}" != registry:5000 \
            && "${authority}" != "${builtin_ip}:5000" ]] || return 1
        [ -z "${seen[${authority}]:-}" ] || return 1
        seen["${authority}"]=1
        KF_EXTERNAL_REGISTRY_ADDRESSES+=("${address}")
        KF_EXTERNAL_REGISTRY_AUTHORITIES+=("${authority}")
        KF_EXTERNAL_REGISTRY_SKIP_VERIFY+=("${skip_verify}")
        KF_EXTERNAL_REGISTRY_AUTH_ENABLED+=("${auth_enabled}")
        KF_EXTERNAL_REGISTRY_COUNT=$((KF_EXTERNAL_REGISTRY_COUNT + 1))
        [ "${KF_EXTERNAL_REGISTRY_COUNT}" -le 64 ] || return 1
    done <<< "${KF_EXTERNAL_REGISTRIES}"
}

# 凭据由管理端单独下发；严格匹配仓库列表，不把输入当作 Shell 或 TOML 执行。
kf_load_external_registry_auth() {
    local file="${KF_EXTERNAL_REGISTRY_AUTH_FILE:-}" index authority token line decoded canonical expected=0
    local -A required=() seen=()
    KF_EXTERNAL_REGISTRY_AUTH_TOKENS=()
    KF_EXTERNAL_REGISTRY_AUTH_COUNT=0
    for ((index=0; index<${KF_EXTERNAL_REGISTRY_COUNT:-0}; index++)); do
        KF_EXTERNAL_REGISTRY_AUTH_TOKENS+=("")
        if [ "${KF_EXTERNAL_REGISTRY_AUTH_ENABLED[index]}" = true ]; then
            required["${KF_EXTERNAL_REGISTRY_AUTHORITIES[index]}"]="${index}"
            expected=$((expected + 1))
        fi
    done
    KF_EXTERNAL_REGISTRY_AUTH_COUNT="${expected}"
    if [ -z "${file}" ]; then [ "${expected}" -eq 0 ]; return; fi
    [ -f "${file}" ] && [ ! -L "${file}" ] || return 1
    [ "$(stat -c '%a' "${file}")" = 600 ] && [ "$(stat -c '%u' "${file}")" = "$(id -u)" ] || return 1
    [ "$(stat -c '%s' "${file}")" -le 1048576 ] || return 1
    while IFS= read -r line || [ -n "${line}" ]; do
        IFS=$'\t' read -r authority token <<< "${line}"
        [ "${line}" = "${authority}"$'\t'"${token}" ] || return 1
        [ -n "${authority}" ] || return 1
        [ -n "${required[${authority}]:-}" ] && [ -z "${seen[${authority}]:-}" ] || return 1
        [[ "${token}" =~ ^[A-Za-z0-9+/]+={0,2}$ ]] && [ "${#token}" -le 8192 ] || return 1
        decoded="$(printf '%s' "${token}" | base64 --decode 2>/dev/null)" || return 1
        canonical="$(printf '%s' "${decoded}" | base64 | tr -d '\n')" || return 1
        [ "${canonical}" = "${token}" ] && [[ "${decoded}" = *:* ]] || return 1
        [[ "${decoded}" != *[$'\x01'-$'\x1f'$'\x7f']* ]] || return 1
        [[ -n "${decoded%%:*}" && -n "${decoded#*:}" ]] || return 1
        index="${required[${authority}]}"
        KF_EXTERNAL_REGISTRY_AUTH_TOKENS[index]="${token}"
        seen["${authority}"]=1
    done < "${file}"
    [ "${#seen[@]}" -eq "${expected}" ]
}

kf_external_registry_auth_config() {
    local index
    kf_load_external_registry_auth || return 1
    [ "${KF_EXTERNAL_REGISTRY_AUTH_COUNT}" -gt 0 ] || return 0
    printf '\n%s\n' '# BEGIN KubeFactory external registry authentication'
    for ((index=0; index<KF_EXTERNAL_REGISTRY_COUNT; index++)); do
        [ "${KF_EXTERNAL_REGISTRY_AUTH_ENABLED[index]}" = true ] || continue
        printf '[plugins."io.containerd.grpc.v1.cri".registry.configs."%s".auth]\n  auth = "%s"\n' \
            "${KF_EXTERNAL_REGISTRY_AUTHORITIES[index]}" "${KF_EXTERNAL_REGISTRY_AUTH_TOKENS[index]}"
    done
    printf '%s\n' '# END KubeFactory external registry authentication'
}

kf_verify_external_registry_auth() {
    local config="$1" expected actual
    expected="$(kf_external_registry_auth_config)" || return 1
    [ -f "${config}" ] && [ ! -L "${config}" ] || return 1
    if [ -n "${expected}" ]; then
        [ "$(stat -c '%a' "${config}")" = 600 ] && [ "$(stat -c '%u' "${config}")" = "$(id -u)" ] || return 1
    fi
    actual="$(awk '
        /^# (BEGIN|END) KubeFoundry external registry authentication$/ { sub(/KubeFoundry/, "KubeFactory") }
        /^# BEGIN KubeFactory external registry authentication$/ { if (inside || seen++) exit 1; inside = 1; print "" }
        inside { print }
        /^# END KubeFactory external registry authentication$/ { if (!inside) exit 1; inside = 0 }
        END { if (inside) exit 1 }
    ' "${config}")" || return 1
    [ "${actual}" = "${expected}" ]
}

kf_external_registry_config() {
    local address="$1" skip_verify="$2"
    printf '%s\n' '# Managed by KubeFactory external registry v0.3.3' \
        "server = \"${address}\"" '' "[host.\"${address}\"]" \
        '  capabilities = ["pull", "resolve", "push"]' || return 1
    if [[ "${address}" = https://* ]]; then
        printf '  skip_verify = %s\n' "${skip_verify}"
    fi
}

kf_install_external_registries() {
    local certs_dir="$1" builtin_ip="$2" builtin_port="$3" index authority target key directory
    local temporary old_key old_target original backup managed mode uid gid extra current
    local -A desired=()
    kf_validate_external_registries "${builtin_ip}" "${builtin_port}" || return 1
    # 不允许 certs.d 或其任一父目录通过符号链接跳出受管范围。
    directory="${certs_dir}"
    while [ "${directory}" != / ]; do
        [ ! -L "${directory}" ] || return 1
        directory="$(dirname "${directory}")"
    done
    kf_prepare_state_directory || return 1
    for ((index=0; index<KF_EXTERNAL_REGISTRY_COUNT; index++)); do
        authority="${KF_EXTERNAL_REGISTRY_AUTHORITIES[index]}"
        target="${certs_dir}/${authority}/hosts.toml"
        directory="${certs_dir}/${authority}"
        [ ! -L "${directory}" ] && { [ ! -e "${directory}" ] || [ -d "${directory}" ]; } || return 1
        key="containerd.external.$(printf '%s' "${authority}" | sha256sum | awk '{print $1}')"
        desired["${key}"]=1
        kf_require_owned_or_absent "${target}" '# Managed by KubeFactory external registry v0.3.3' || return 1
        if [ -e "${target}" ]; then
            _kf_manifest_line "${key}" >/dev/null || return 1
        fi
    done
    # 移除上次配置但本次不再需要的仓库，仅接受原始不存在且校验和未变的清单记录。
    while IFS=$'\t' read -r old_key old_target original backup managed mode uid gid extra; do
        [[ "${old_key}" = containerd.external.* ]] || continue
        authority="${old_target#"${certs_dir}/"}"
        authority="${authority%/hosts.toml}"
        [[ "${authority}" != */* && "${authority}" != . && "${authority}" != .. ]] || return 1
        [ "${old_target}" = "${certs_dir}/${authority}/hosts.toml" ] || return 1
        key="containerd.external.$(printf '%s' "${authority}" | sha256sum | awk '{print $1}')"
        [ "${old_key}" = "${key}" ] && [ "${original}" = ABSENT ] && [ "${backup}" = - ] \
            && [ "${mode}" = - ] && [ "${uid}" = - ] && [ "${gid}" = - ] && [ -z "${extra:-}" ] || return 1
        [ ! -L "${certs_dir}/${authority}" ] || return 1
        if [ -n "${desired[${key}]:-}" ] && [ "${managed}" = PENDING ]; then continue; fi
        [[ "${managed}" =~ ^[0-9a-f]{64}$ ]] || return 1
        if [ -e "${old_target}" ] || [ -L "${old_target}" ]; then
            kf_require_owned_or_absent "${old_target}" '# Managed by KubeFactory external registry v0.3.3' || return 1
            current="$(kf_sha256 "${old_target}")"
            [ "${current}" = "${managed}" ] || return 1
        else
            [ -z "${desired[${key}]:-}" ] || return 1
        fi
    done < "${KF_MANAGED_MANIFEST}"
    for ((index=0; index<KF_EXTERNAL_REGISTRY_COUNT; index++)); do
        authority="${KF_EXTERNAL_REGISTRY_AUTHORITIES[index]}"
        target="${certs_dir}/${authority}/hosts.toml"
        key="containerd.external.$(printf '%s' "${authority}" | sha256sum | awk '{print $1}')"
        temporary="$(mktemp)" || return 1
        kf_external_registry_config "${KF_EXTERNAL_REGISTRY_ADDRESSES[index]}" \
            "${KF_EXTERNAL_REGISTRY_SKIP_VERIFY[index]}" > "${temporary}" \
            || { rm -f -- "${temporary}"; return 1; }
        if ! kf_install_replacement "${temporary}" "${target}" "${key}" 0644; then
            rm -f -- "${temporary}"
            return 1
        fi
        rm -f -- "${temporary}"
    done
    while IFS=$'\t' read -r old_key old_target _; do
        [[ "${old_key}" = containerd.external.* ]] || continue
        [ -z "${desired[${old_key}]:-}" ] || continue
        rm -f -- "${old_target}" || return 1
        rmdir -- "$(dirname "${old_target}")" 2>/dev/null || true
    done < "${KF_MANAGED_MANIFEST}"
    temporary="${KF_MANAGED_MANIFEST}.external.$$"
    awk -F '\t' '$1 !~ /^containerd.external\./ { print }' "${KF_MANAGED_MANIFEST}" > "${temporary}" || return 1
    for key in "${!desired[@]}"; do
        _kf_manifest_line "${key}" >> "${temporary}" || { rm -f -- "${temporary}"; return 1; }
    done
    chmod 0600 "${temporary}" && mv -f -- "${temporary}" "${KF_MANAGED_MANIFEST}"
}

kf_verify_external_registries() {
    local certs_dir="$1" builtin_ip="$2" builtin_port="$3" index authority target key line current
    local -A desired=()
    kf_validate_external_registries "${builtin_ip}" "${builtin_port}" || return 1
    [ "$(readlink -m -- "${certs_dir}")" = "${certs_dir}" ] || return 1
    for ((index=0; index<KF_EXTERNAL_REGISTRY_COUNT; index++)); do
        authority="${KF_EXTERNAL_REGISTRY_AUTHORITIES[index]}"
        target="${certs_dir}/${authority}/hosts.toml"
        [ "$(readlink -m -- "$(dirname "${target}")")" = "$(dirname "${target}")" ] || return 1
        [ -f "${target}" ] && [ ! -L "${target}" ] || return 1
        cmp -s "${target}" <(kf_external_registry_config "${KF_EXTERNAL_REGISTRY_ADDRESSES[index]}" \
            "${KF_EXTERNAL_REGISTRY_SKIP_VERIFY[index]}") || return 1
        key="containerd.external.$(printf '%s' "${authority}" | sha256sum | awk '{print $1}')"
        desired["${key}"]=1
        line="$(_kf_manifest_line "${key}")" || return 1
        current="$(kf_sha256 "${target}")"
        [ "${line}" = "${key}"$'\t'"${target}"$'\tABSENT\t-\t'"${current}"$'\t-\t-\t-' ] || return 1
    done
    if [ -f "${KF_MANAGED_MANIFEST}" ]; then
        while IFS=$'\t' read -r key _; do
            [[ "${key}" = containerd.external.* ]] || continue
            [ -n "${desired[${key}]:-}" ] || return 1
        done < "${KF_MANAGED_MANIFEST}"
    fi
}
