<template>
  <section class="component-versions" :aria-label="title">
    <h2>{{ title }}</h2>
    <p v-if="!displayVersions.length" class="field-hint" role="status">暂无可展示的组件版本。</p>
    <ul v-else class="component-version-list">
      <li v-for="version in displayVersions" :key="version.key">
        <div><strong>{{ version.name }}</strong><small>{{ kindLabel(version.kind) }}</small></div>
        <div><span class="version-number">{{ version.version || '未知' }}</span><small v-if="version.kind === 'helm'">Chart：{{ version.reference }}</small></div>
        <small class="version-reference" :title="version.reference">{{ version.kind === 'image' ? version.reference : version.source }}</small>
      </li>
    </ul>
  </section>
</template>

<script setup>
import { computed } from 'vue';

const props = defineProps({ versions: { type: Array, default: () => [] }, title: { type: String, default: '计划安装组件版本' } });
const displayVersions = computed(() => {
  const groups = new Map();
  const priority = { helm: 4, binary: 3, operator: 2, image: 1 };
  for (const row of props.versions) {
    // 同一组件的 Chart、镜像及不同来源共用一项；不同组件不按名称相似度模糊合并。
    const name = (row.name || row.key || '').trim().toLowerCase().replace(/[\s_]+/g, '-');
    const key = JSON.stringify([row.component || '', name]);
    let group = groups.get(key);
    if (!group) {
      group = { row, versions: new Map(), charts: new Set() };
      groups.set(key, group);
    } else if ((priority[row.kind] || 0) > (priority[group.row.kind] || 0)) {
      group.row = row;
    }
    const version = (row.version || '未知').trim() || '未知';
    const normalized = version.replace(/^v(?=\d)/i, '');
    if (!group.versions.has(normalized)) group.versions.set(normalized, version);
    if (row.kind === 'helm' && row.reference) group.charts.add(row.reference);
  }
  return [...groups.entries()].map(([key, group]) => ({
    ...group.row, key, version: [...group.versions.values()].join(' / '),
    reference: group.charts.size ? [...group.charts].join(' / ') : group.row.reference
  }));
});
function kindLabel(kind) { return { binary: '软件版本', image: '镜像版本', helm: '应用与 Chart 版本', operator: '产品版本' }[kind] || '组件版本'; }
</script>

<style scoped>
.component-versions { min-width: 0; }
.component-versions h2 { font-size: 1.125rem; margin: 0 0 1rem; }
.component-version-list { list-style: none; padding: 0; margin: 0; }
.component-version-list li { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); gap: .5rem 1rem; padding: .75rem 0; border-bottom: 1px solid var(--el-border-color-light); }
.component-version-list strong, .component-version-list small { display: block; }
.component-version-list small { color: var(--el-text-color-secondary); overflow-wrap: anywhere; }
.version-number { font-variant-numeric: tabular-nums; font-weight: 600; overflow-wrap: anywhere; }
.version-reference { grid-column: 1 / -1; }
@media (max-width: 520px) { .component-version-list li { grid-template-columns: minmax(0, 1fr); } }
</style>
