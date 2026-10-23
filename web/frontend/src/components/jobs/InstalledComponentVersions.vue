<template>
  <section class="installed-versions" aria-labelledby="installed-version-heading">
    <h2 id="installed-version-heading">组件版本验证</h2>
    <el-skeleton v-if="loading" :rows="3" animated aria-label="正在加载已安装版本" />
    <div v-else-if="error" role="alert"><p>{{ error }}</p><el-button @click="$emit('retry')">重试版本查询</el-button></div>
    <template v-else>
      <p class="field-hint" role="status">{{ report.message }}<span v-if="report.collectedAt"> · 检测时间 {{ report.collectedAt }}</span></p>
      <p v-if="report.available && report.items.length" class="version-summary">一致 {{ counts.matched }} 项 · 版本不一致 {{ counts.mismatch }} 项 · 未验证 {{ counts.unverified }} 项</p>
      <ul v-if="report.available" class="installed-version-list">
        <li v-for="row in report.items" :key="row.key">
          <div><strong>{{ row.name }}</strong><small>{{ row.target }}</small></div>
          <div><small>计划版本</small><span>{{ row.planned || '未知' }}</span></div>
          <div><small>实际版本</small><strong>{{ row.actual || '未检测到' }}</strong></div>
          <el-tag :type="row.status === 'matched' ? 'success' : 'warning'">{{ { matched: '一致', mismatch: '版本不一致', unverified: '未验证' }[row.status] || '未验证' }}</el-tag>
          <details class="version-evidence"><summary>检测依据</summary><small>{{ row.source }}<span v-if="row.reference"> · {{ row.reference }}</span><span v-if="row.detail"> · {{ row.detail }}</span></small></details>
        </li>
      </ul>
    </template>
  </section>
</template>

<script setup>
import { computed } from 'vue';
const props = defineProps({
  report: { type: Object, default: () => ({ available: false, items: [] }) },
  loading: { type: Boolean, default: false },
  error: { type: String, default: '' }
});
defineEmits(['retry']);
const counts = computed(() => (props.report.items || []).reduce((result, row) => {
  const status = ['matched', 'mismatch'].includes(row.status) ? row.status : 'unverified';
  result[status]++;
  return result;
}, { matched: 0, mismatch: 0, unverified: 0 }));
</script>

<style scoped>
.installed-versions { min-width: 0; }
.installed-versions h2 { margin: 0 0 1rem; font-size: 1.125rem; }
.version-summary { color: var(--el-text-color-regular); }
.installed-version-list { list-style: none; padding: 0; }
.installed-version-list li { display: grid; grid-template-columns: minmax(0, 1.25fr) repeat(2, minmax(0, 1fr)) auto; gap: .5rem 1rem; padding: .75rem 0; border-bottom: 1px solid var(--el-border-color-light); }
.installed-version-list small { display: block; color: var(--el-text-color-secondary); overflow-wrap: anywhere; }
.installed-version-list .el-tag { justify-self: start; align-self: start; }
.version-evidence { grid-column: 1 / -1; }
.version-evidence summary { width: fit-content; cursor: pointer; color: var(--el-text-color-secondary); font-size: .875rem; }
.version-evidence small { margin-top: .5rem; }
@media (max-width: 768px) { .installed-version-list li { grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); } }
@media (max-width: 520px) { .installed-version-list li { grid-template-columns: minmax(0, 1fr); } }
</style>
