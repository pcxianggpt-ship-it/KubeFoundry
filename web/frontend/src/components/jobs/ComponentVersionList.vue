<template>
  <section class="component-versions" :aria-label="title">
    <h2>{{ title }}</h2>
    <p v-if="!versions.length" class="field-hint" role="status">暂无可展示的组件版本。</p>
    <ul v-else class="component-version-list">
      <li v-for="version in versions" :key="version.key">
        <div><strong>{{ version.name }}</strong><small>{{ kindLabel(version.kind) }}</small></div>
        <div><span class="version-number">{{ version.version || '未知' }}</span><small v-if="version.kind === 'helm'">Chart：{{ version.reference }}</small></div>
        <small class="version-reference" :title="version.reference">{{ version.kind === 'image' ? version.reference : version.source }}</small>
      </li>
    </ul>
  </section>
</template>

<script setup>
defineProps({ versions: { type: Array, default: () => [] }, title: { type: String, default: '计划安装组件版本' } });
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
