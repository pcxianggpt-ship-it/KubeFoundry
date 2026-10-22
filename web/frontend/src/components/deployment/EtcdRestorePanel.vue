<template>
  <section class="install-history etcd-restore-panel" aria-labelledby="etcd-backups-title">
    <div class="panel-heading">
      <div><h2 id="etcd-backups-title">从 etcd 备份恢复</h2><p>恢复到备份时间点，保持 Kubernetes {{ cluster.k8s_version || '' }} 和原有节点不变。</p></div>
      <el-button :icon="Refresh" :loading="loading" :disabled="submitting" @click="load">读取备份</el-button>
    </div>
    <EtcdSnapshotImport :cluster-id="cluster.id" :busy="busy || submitting" @imported="load" @processing="importing = $event" />
    <el-skeleton v-if="loading" :rows="3" animated aria-label="正在读取 etcd 备份" />
    <p v-else-if="errorMessage" class="form-error" role="alert">{{ errorMessage }}</p>
    <template v-else>
      <p v-for="failure in scanErrors" :key="failure.node_id" class="form-error" role="alert">{{ failure.hostname }}：{{ failure.message }}</p>
      <p v-if="restriction" class="field-hint">{{ restriction }}</p>
      <p v-if="!backups.length" class="empty-copy">暂无可用的 etcd 备份记录。</p>
      <div v-else class="cluster-table-wrap">
        <table class="cluster-table">
          <thead><tr><th scope="col">备份时间</th><th scope="col">来源节点</th><th scope="col">修订号</th><th scope="col">完整性</th><th scope="col"><span class="visually-hidden">操作</span></th></tr></thead>
          <tbody><tr v-for="backup in backups" :key="`${backup.node_id}:${backup.backup_id}`">
            <td>{{ formatTime(backup.created_at) }}<small v-if="backup.source === 'imported'">导入：{{ formatTime(backup.imported_at) }} · {{ backup.original_filename }}</small><small>{{ backup.backup_id }}</small></td>
            <td>{{ backup.hostname }}</td><td>{{ backup.revision || '-' }}</td>
            <td>{{ backup.integrity === 'verified' ? '校验通过' : '校验失败' }}<small v-if="backup.message">{{ backup.message }}</small></td>
            <td><el-button data-testid="select-backup-restore" type="primary" plain :disabled="!canRestore(backup)" @click="selectBackup(backup)">选择恢复</el-button></td>
          </tr></tbody>
        </table>
      </div>
    </template>
    <el-dialog v-model="confirmationOpen" title="确认恢复集群" width="min(560px, 92vw)" :close-on-click-modal="false" :close-on-press-escape="!submitting" :show-close="!submitting" @closed="clearConfirmation">
      <template v-if="selected">
        <el-alert type="warning" title="备份之后的 Kubernetes 对象变更将被替换" show-icon :closable="false" />
        <p>集群：<strong>{{ cluster.name }}</strong></p>
        <p>备份：{{ selected.backup_id }}（{{ selected.hostname }}）</p>
        <p>恢复会暂时中断控制面。etcd 备份不包含持久卷内的业务数据。</p>
        <p>如果新控制面已开放后验证失败，系统会保留恢复前后的数据并停止写入，需要人工处理。</p>
        <el-checkbox v-model="acknowledged" :disabled="submitting">我已了解恢复范围和中断影响</el-checkbox>
        <el-form-item :label="`请输入 ${expectedPhrase} 继续`">
          <el-input v-model="phrase" :placeholder="expectedPhrase" :disabled="submitting" autocomplete="off" />
        </el-form-item>
        <p v-if="submitError" role="alert" class="form-error">{{ submitError }}</p>
      </template>
      <template #footer>
        <el-button :disabled="submitting" @click="confirmationOpen = false">取消</el-button>
        <el-button type="danger" :loading="submitting" :disabled="!confirmed" @click="submit">创建恢复任务</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<script setup>
import { computed, onMounted, ref, watch } from 'vue';
import { useRouter } from 'vue-router';
import { Refresh } from '@element-plus/icons-vue';
import { listEtcdBackups, restoreCluster } from '../../api/client';
import { safeErrorMessage } from '../../utils/redaction';
import EtcdSnapshotImport from './EtcdSnapshotImport.vue';

const props = defineProps({ cluster: { type: Object, required: true }, busy: Boolean });
const emit = defineEmits(['import-busy']);
const importing = ref(false);
watch(importing, value => { emit('import-busy', value); if (value) confirmationOpen.value = false; });
const router = useRouter();
const loading = ref(true);
const backups = ref([]);
const supported = ref(false);
const restriction = ref('');
const errorMessage = ref('');
const scanErrors = ref([]);
const selected = ref(null);
const confirmationOpen = ref(false);
const acknowledged = ref(false);
const phrase = ref('');
const submitting = ref(false);
const submitError = ref('');
let sequence = 0;
const expectedPhrase = computed(() => `RESTORE ${props.cluster.name}`);
const confirmed = computed(() => selected.value && canRestore(selected.value)
  && acknowledged.value && phrase.value === expectedPhrase.value && !submitting.value);
onMounted(load);
watch(() => props.cluster.id, () => { confirmationOpen.value = false; clearConfirmation(); load(); });
watch(() => props.busy, value => { if (value && !submitting.value) confirmationOpen.value = false; });
function canRestore(backup) { return supported.value && !props.busy && !importing.value && !loading.value
  && props.cluster.configuration_locked && backup.source_validated !== false && backup.integrity === 'verified' && /^[a-f0-9]{64}$/.test(backup.sha256 || ''); }
function clearConfirmation() { selected.value = null; acknowledged.value = false; phrase.value = ''; submitError.value = ''; }
function selectBackup(backup) {
  if (!canRestore(backup)) return;
  clearConfirmation(); selected.value = { ...backup }; confirmationOpen.value = true;
}
function formatTime(value) { if (!value) return '原备份时间未知'; const date = new Date(value); return Number.isNaN(date.getTime()) ? value : date.toLocaleString('zh-CN', { hour12: false }); }
async function load() {
  const requestSequence = ++sequence;
  const clusterId = String(props.cluster.id);
  loading.value = true; errorMessage.value = ''; supported.value = false; backups.value = []; scanErrors.value = [];
  confirmationOpen.value = false;
  try {
    const result = await listEtcdBackups(clusterId);
    if (requestSequence !== sequence) return;
    backups.value = result.items || []; scanErrors.value = result.errors || [];
    supported.value = result.restore_supported === true; restriction.value = result.restriction || '';
  } catch (error) {
    if (requestSequence === sequence) errorMessage.value = safeErrorMessage(error, '无法读取 etcd 备份。');
  } finally { if (requestSequence === sequence) loading.value = false; }
}
async function submit() {
  if (!confirmed.value) return;
  const clusterId = String(props.cluster.id);
  const backup = selected.value;
  submitting.value = true; submitError.value = '';
  try {
    const result = await restoreCluster(clusterId, { node_id: backup.node_id, backup_id: backup.backup_id,
      sha256: backup.sha256, acknowledged: true, confirmation_phrase: phrase.value });
    if (clusterId !== String(props.cluster.id)) return;
    confirmationOpen.value = false;
    await router.push({ name: 'recovery-job-execution', params: { clusterId, jobId: String(result.job_id) } });
  } catch (error) {
    if (clusterId === String(props.cluster.id)) submitError.value = safeErrorMessage(error, '恢复任务创建失败。');
  } finally { submitting.value = false; }
}
</script>

<style scoped>
.etcd-restore-panel { margin-top: 32px; }
.panel-heading p { color: var(--kf-muted); font-size: 14px; }
td small { display: block; max-width: 360px; overflow-wrap: anywhere; color: var(--kf-muted); margin-top: 6px; }
</style>
