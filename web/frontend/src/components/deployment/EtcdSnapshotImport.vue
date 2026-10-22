<template>
  <section class="etcd-snapshot-import" aria-labelledby="etcd-import-heading">
    <h3 id="etcd-import-heading">导入原集群快照</h3>
    <p id="etcd-import-hint" class="field-hint">选择原集群导出的原始快照文件。默认最多 2 GiB，实际限制由管理端配置决定。导入只做校验和登记，恢复需要另行确认。</p>
    <div class="import-actions">
      <label class="snapshot-file-label">快照文件<input :key="inputKey" data-testid="etcd-import-file" type="file" aria-describedby="etcd-import-hint" :disabled="uploading || busy || processing" @change="selectFile"></label>
      <el-button data-testid="etcd-import-submit" type="primary" :disabled="!file || busy || processing" :loading="uploading" @click="submit">上传并校验</el-button>
      <el-button v-if="uploading" @click="controller?.abort()">取消上传</el-button>
    </div>
    <el-progress v-if="uploading" :percentage="progress" :aria-label="`快照上传进度 ${progress}%`" />
    <p v-if="error" role="alert" class="form-error">{{ error }}</p>
    <div v-if="recordError" role="alert" class="form-error"><p>{{ recordError }}</p><el-button data-testid="retry-import-records" :loading="loading" @click="load">重试导入记录</el-button></div>
    <p v-if="loading && !records.length" role="status">正在读取导入记录…</p>
    <ul v-else class="import-records" aria-label="快照导入记录">
      <li v-for="record in records" :key="record.id">
        <div><strong>{{ record.filename }}</strong><small>{{ record.message }}</small><small v-if="record.revision">revision {{ record.revision }}</small><small v-if="record.cleanup_pending && ['ready', 'failed'].includes(record.status)" role="status">私有暂存清理待重试，再次导入或重启管理端时自动回收。</small></div>
        <el-tag :type="record.status === 'ready' ? 'success' : record.status === 'failed' ? 'danger' : 'info'">{{ labels[record.status] || '等待处理' }}</el-tag>
        <RouterLink :to="{ name: 'recovery-job-execution', params: { clusterId: String(clusterId), jobId: String(record.job_id) } }">查看导入任务 #{{ record.job_id }}</RouterLink>
      </li>
    </ul>
  </section>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { RouterLink } from 'vue-router';
import { importEtcdSnapshot, listEtcdImports } from '../../api/client';
import { safeErrorMessage } from '../../utils/redaction';
const props = defineProps({ clusterId: { type: [String, Number], required: true }, busy: Boolean });
const emit = defineEmits(['imported', 'processing']);
const labels = { queued: '等待校验', transferring: '传输中', validating: '校验中', registering: '登记中', ready: '可选择恢复', failed: '导入失败' };
const records = ref([]), file = ref(null), error = ref(''), loading = ref(true), uploading = ref(false), progress = ref(0), inputKey = ref(0);
const recordError = ref('');
const processing = computed(() => records.value.some(record => !['ready', 'failed'].includes(record.status)));
watch(() => processing.value || uploading.value, value => emit('processing', value), { immediate: true });
const notified = new Set();
let controller, timer, sequence = 0, disposed = false;
onMounted(load);
watch(() => props.clusterId, () => { controller?.abort(); clearTimeout(timer); records.value = []; file.value = null; error.value = ''; recordError.value = ''; inputKey.value++; notified.clear(); load(); });
onBeforeUnmount(() => { disposed = true; sequence++; controller?.abort(); clearTimeout(timer); });
function selectFile(event) { file.value = event.target.files?.[0] || null; error.value = ''; }
async function load() {
  const request = ++sequence;
  clearTimeout(timer);
  loading.value = true;
  try {
    const values = await listEtcdImports(props.clusterId);
    if (request !== sequence || disposed) return;
    records.value = Array.isArray(values) ? values : values.items || [];
    recordError.value = '';
    for (const record of records.value.filter(value => value.status === 'ready')) {
      if (!notified.has(record.id)) { notified.add(record.id); emit('imported'); }
    }
  } catch (failure) { if (request === sequence && !disposed) recordError.value = safeErrorMessage(failure, '导入记录加载失败'); }
  finally {
    if (request === sequence && !disposed) { loading.value = false; if (processing.value) timer = setTimeout(load, 2000); }
  }
}
async function submit() {
  if (!file.value || props.busy || processing.value || uploading.value) return;
  const clusterId = String(props.clusterId);
  uploading.value = true; error.value = ''; progress.value = 0; controller = new AbortController();
  try {
    await importEtcdSnapshot(clusterId, file.value, { signal: controller.signal, onProgress: value => { progress.value = value; } });
    if (!disposed && clusterId === String(props.clusterId)) { file.value = null; inputKey.value++; await load(); }
  } catch (failure) {
    if (!disposed && clusterId === String(props.clusterId)) {
      error.value = failure.name === 'AbortError' ? '上传已取消；可读取导入记录确认是否已受理。' : safeErrorMessage(failure, '快照上传失败');
      await load();
    }
  } finally { uploading.value = false; }
}
</script>

<style scoped>
.etcd-snapshot-import { margin: 1.5rem 0; padding: 1rem 0; border-top: 1px solid var(--el-border-color-light); border-bottom: 1px solid var(--el-border-color-light); }
.import-actions { display: flex; align-items: end; flex-wrap: wrap; gap: .75rem; margin: 1rem 0; }
.snapshot-file-label { display: flex; flex-direction: column; gap: .5rem; min-width: 0; max-width: 100%; }
.snapshot-file-label input { max-width: 100%; }
.import-records { list-style: none; padding: 0; }
.import-records li { display: flex; flex-wrap: wrap; align-items: center; gap: .75rem; padding: .75rem 0; }
.import-records small { display: block; color: var(--el-text-color-secondary); }
.import-records strong, .import-records small { overflow-wrap: anywhere; }
.import-records li > div { flex: 1 1 15rem; min-width: 0; }
</style>
