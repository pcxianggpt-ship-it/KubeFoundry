<template>
  <section class="node-ssh-key-help" data-testid="node-ssh-key-help" aria-label="SSH 公钥写入配置方法">
    <h3>SSH 公钥写入配置方法</h3>
    <p>安装器未能向 SSH 登录账号的 authorized_keys 写入公钥。请在对应节点使用相同账号检查家目录和 .ssh 权限。</p>
    <details v-for="(entry, index) in entries" :key="entry.id" :open="index === 0">
      <summary>{{ entry.hostname }}（{{ entry.ip }}），SSH 用户：{{ entry.username }}</summary>
      <template v-if="entry.inspectCommand">
        <p>1. 使用 {{ entry.username }} 登录该节点，在 Bash 中检查账号、家目录和文件权限：</p>
        <pre><code>{{ entry.inspectCommand }}</code></pre>
        <p>确认 id -un 与上面的 SSH 用户一致，HOME 与 getent 输出的家目录一致；路径异常或属主不符时，先交管理员核对。</p>
        <p>2. 核对无误后，以该 SSH 登录账号执行以下命令，保留原有公钥：</p>
        <pre><code>{{ prepareCommand }}</code></pre>
        <p>输出“authorized_keys 可写”后，点击“重新测试全部节点”，由安装器重新写入并验证集群公钥。</p>
        <p>若仍失败，可检查目录路径、磁盘空间及 inode：</p>
        <pre><code>ls -ld -- "$HOME" "$HOME/.ssh" "$HOME/.ssh/authorized_keys"
df -h "$HOME"
df -i "$HOME"</code></pre>
        <p>请管理员检查路径属主、父目录权限、只读挂载、磁盘配额和不可修改属性。SELinux 启用时，核对并恢复该 SSH 目录的默认安全上下文。不要清空 authorized_keys 或关闭 SELinux。</p>
      </template>
      <p v-else>无法为此 SSH 用户名自动生成检查命令，请管理员核对实际账号、家目录及 .ssh 权限。</p>
    </details>
  </section>
</template>

<script setup>
import { computed } from 'vue';

const props = defineProps({
  nodes: { type: Array, default: () => [] }
});

const entries = computed(() => props.nodes.map((node) => {
  const username = String(node.ssh_user || '');
  const entry = { id: node.id, hostname: node.hostname || '未命名节点', ip: node.ip, username };
  if (!/^[a-z_][a-z0-9_-]{0,31}$/.test(username)) return entry;
  return {
    ...entry,
    inspectCommand: `id -un\nprintf 'HOME=%s\\n' "$HOME"\ngetent passwd ${username}\nls -ld -- "$HOME" "$HOME/.ssh" "$HOME/.ssh/authorized_keys"`
  };
}));

const prepareCommand = `(
  set -e
  if [ -z "$HOME" ] || [ "$HOME" = / ] || [ ! -d "$HOME" ]; then
    printf '%s\\n' '家目录异常，请交管理员核对' >&2
    exit 1
  fi
  for path in "$HOME/.ssh" "$HOME/.ssh/authorized_keys"; do
    if [ -L "$path" ] || { [ -e "$path" ] && [ ! -O "$path" ]; }; then
      printf '%s\\n' '路径为符号链接或属主不符，请交管理员核对' >&2
      exit 1
    fi
  done
  if [ -e "$HOME/.ssh" ] && [ ! -d "$HOME/.ssh" ]; then
    printf '%s\\n' '.ssh 不是目录，请交管理员核对' >&2
    exit 1
  fi
  if [ -e "$HOME/.ssh/authorized_keys" ] && [ ! -f "$HOME/.ssh/authorized_keys" ]; then
    printf '%s\\n' 'authorized_keys 不是普通文件，请交管理员核对' >&2
    exit 1
  fi
  umask 077
  mkdir -p -- "$HOME/.ssh"
  chmod 700 -- "$HOME/.ssh"
  touch -- "$HOME/.ssh/authorized_keys"
  chmod 600 -- "$HOME/.ssh/authorized_keys"
  test -w "$HOME/.ssh/authorized_keys"
  printf '%s\\n' 'authorized_keys 可写'
)`;
</script>

<style scoped>
.node-ssh-key-help {
  min-width: 0;
  margin-top: 16px;
  padding: 16px;
  color: var(--kf-text);
  background: var(--kf-surface-subtle);
  border: 1px solid var(--kf-border);
  border-radius: 8px;
  overflow-wrap: anywhere;
}

.node-ssh-key-help h3 {
  margin: 0 0 12px;
  font-size: 16px;
}

.node-ssh-key-help p {
  margin: 12px 0;
  line-height: 1.6;
}

.node-ssh-key-help details + details {
  margin-top: 12px;
}

.node-ssh-key-help summary {
  color: var(--kf-primary);
  cursor: pointer;
}

.node-ssh-key-help pre {
  max-width: 100%;
  padding: 12px;
  overflow-x: auto;
  background: var(--kf-surface);
  border: 1px solid var(--kf-border);
  border-radius: 6px;
}
</style>
