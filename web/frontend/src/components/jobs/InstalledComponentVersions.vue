<template>
  <section class="installed-versions" aria-labelledby="installed-version-heading">
    <h2 id="installed-version-heading">已安装组件版本</h2>
    <el-skeleton v-if="loading" :rows="3" animated aria-label="正在加载已安装版本" />
    <div v-else-if="error" role="alert"><p>{{ error }}</p><el-button @click="load">重试版本查询</el-button></div>
    <template v-else>
      <p class="field-hint" role="status">{{ report.message }}<span v-if="report.collectedAt"> · 检测时间 {{ report.collectedAt }}</span></p>
      <ul v-if="report.available" class="installed-version-list">
        <li v-for="row in report.items" :key="row.key">
          <div><strong>{{ row.name }}</strong><small>{{ row.target }}</small></div>
          <div><small>计划版本</small><span>{{ row.planned || '未知' }}</span></div>
          <div><small>实际版本</small><strong>{{ row.actual || '未检测到' }}</strong></div>
          <el-tag :type="row.status === 'matched' ? 'success' : 'warning'">{{ { matched: '一致', mismatch: '版本不一致', unverified: '未验证' }[row.status] || '未验证' }}</el-tag>
          <small class="version-evidence">{{ row.source }}<span v-if="row.reference"> · {{ row.reference }}</span><span v-if="row.detail"> · {{ row.detail }}</span></small>
        </li>
      </ul>
    </template>
  </section>
</template>

<script setup>
import { onMounted, ref, watch } from 'vue';
import { getJobComponentVersions } from '../../api/client';
import { safeErrorMessage } from '../../utils/redaction';
const props = defineProps({ jobId: { type: [Number, String], required: true } });
const report = ref({ available: false, items: [] });
const loading = ref(true);
const error = ref('');
let sequence = 0;
onMounted(load);
watch(() => props.jobId, load);
async function load() {
  const request = ++sequence;
  loading.value = true; error.value = '';
  try {
    const data = await getJobComponentVersions(props.jobId);
    if (request === sequence) report.value = data;
  } catch (failure) {
    if (request === sequence) error.value = safeErrorMessage(failure, '组件版本报告加载失败');
  } finally { if (request === sequence) loading.value = false; }
}
</script>

<style scoped>
.installed-versions { margin-bottom: 1.5rem; padding: 1.5rem; border: 1px solid var(--el-border-color-light); border-radius: var(--el-border-radius-base); }
.installed-versions h2 { margin: 0 0 1rem; font-size: 1.125rem; }
.installed-version-list { list-style: none; padding: 0; }
.installed-version-list li { display: grid; grid-template-columns: minmax(0, 1.25fr) repeat(2, minmax(0, 1fr)) auto; gap: .5rem 1rem; padding: .75rem 0; border-bottom: 1px solid var(--el-border-color-light); }
.installed-version-list small { display: block; color: var(--el-text-color-secondary); overflow-wrap: anywhere; }
.version-evidence { grid-column: 1 / -1; }
@media (max-width: 768px) { .installed-version-list li { grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); } }
@media (max-width: 520px) { .installed-versions { padding: 1rem; } .installed-version-list li { grid-template-columns: minmax(0, 1fr); } }
</style>
