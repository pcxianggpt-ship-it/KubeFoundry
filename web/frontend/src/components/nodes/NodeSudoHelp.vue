<template>
  <section id="node-sudo-help" class="node-sudo-help" data-testid="node-sudo-help" aria-label="免密 sudo 配置方法">
    <h3>免密 sudo 配置方法</h3>
    <p>请管理员以 root 身份，在需要授权的每台节点上配置对应的 SSH 用户。SSH 登录密码不能代替免密 sudo 授权。</p>
    <p>以下规则允许该账号免密执行全部 sudo 命令，等价于完整 root 权限，请使用专用部署账号。</p>
    <p v-if="!entries.length">当前未配置普通 SSH 账号。实际 UID=0 的 root 账号无需 sudo；使用普通账号时，请先保存该节点的 SSH 用户，再查看对应配置。</p>
    <details v-for="(entry, index) in entries" :key="entry.id" :open="index === 0">
      <summary>{{ entry.hostname }}（{{ entry.ip }}），SSH 用户：{{ entry.username }}</summary>
      <template v-if="entry.file">
        <p>1. 以 root 编辑独立配置文件；若文件已存在，请保留原有规则：</p>
        <pre><code>visudo -f {{ entry.file }}</code></pre>
        <p>添加以下规则并保存：</p>
        <pre><code>{{ entry.rules }}</code></pre>
        <p>2. 设置文件权限，并检查所有 sudoers 配置：</p>
        <pre><code>chown root:root {{ entry.file }}
chmod 0440 {{ entry.file }}
visudo -c</code></pre>
        <p>
          检查结果必须包含该文件且无语法错误。若未加载，请使用 visudo 确认 /etc/sudoers 中存在
          <code>#includedir /etc/sudoers.d</code> 或 <code>@includedir /etc/sudoers.d</code>。
        </p>
        <p>3. 退出 root，使用该节点的 {{ entry.username }} 账号执行以下命令：</p>
        <pre><code>sudo -n -k -H -u root -- /bin/bash -p -c '/usr/bin/id -u'</code></pre>
        <p>应直接输出 0、退出码为 0，且不询问密码。完成后点击“重新测试全部节点”。</p>
      </template>
      <p v-else>无法为此 SSH 用户名自动生成配置命令，请管理员核对实际账号并手动配置免密 sudo。</p>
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
  // 仅生成普通小写账号的规则，避免命令注入或将 ALL 等名称解释成 sudoers 别名。
  if (username === 'root' || !/^[a-z_][a-z0-9_-]{0,31}$/.test(username)) return entry;
  return {
    ...entry,
    file: `/etc/sudoers.d/zz-kubefoundry-${username}`,
    rules: `Defaults:${username} !requiretty\n${username} ALL=(ALL:ALL) NOPASSWD: ALL`
  };
}));
</script>

<style scoped>
.node-sudo-help {
  min-width: 0;
  margin-top: 16px;
  padding: 16px;
  color: var(--kf-text);
  background: var(--kf-surface-subtle);
  border: 1px solid var(--kf-border);
  border-radius: 8px;
  overflow-wrap: anywhere;
}

.node-sudo-help h3 {
  margin: 0 0 12px;
  font-size: 16px;
}

.node-sudo-help p {
  margin: 12px 0;
  line-height: 1.6;
}

.node-sudo-help details + details {
  margin-top: 12px;
}

.node-sudo-help summary {
  color: var(--kf-primary);
  cursor: pointer;
}

.node-sudo-help pre {
  max-width: 100%;
  padding: 12px;
  overflow-x: auto;
  background: var(--kf-surface);
  border: 1px solid var(--kf-border);
  border-radius: 6px;
}
</style>
