<template>
  <section class="kubemate-components-view">
    <div class="section-heading">
      <div>
        <p class="section-kicker">{{ management ? 'Kubemate 组件' : '03 / Kubemate 组件' }}</p>
        <h2>{{ management ? '组件配置与操作' : 'Kubemate 组件配置' }}</h2>
        <p class="component-stage-intro">{{ management ? '启用并保存未安装组件后，可按组加装；已安装组件可卸载或重装。' : '选择要在 Kubernetes 基础安装后部署的组件组。' }}</p>
      </div>
      <el-button
        data-testid="save-components"
        type="primary"
        :icon="Check"
        :disabled="configurationBlocked || loading || saving || operationPending || operationAccepted || nfsInvalid || minioInvalid || redisInvalid || (management && !configurationDirty)"
        :loading="saving"
        @click="save"
      >{{ management ? '保存组件配置' : '保存并下一步' }}</el-button>
    </div>

    <el-skeleton v-if="loading" class="component-skeleton" :rows="8" animated aria-label="正在加载组件配置" />

    <section v-else-if="errorMessage" class="inline-error" role="alert">
      <span>{{ errorMessage }}</span>
      <el-button :icon="Refresh" @click="load">重新加载</el-button>
    </section>

    <template v-else>
      <el-alert
        v-if="locked && !management"
        class="configuration-lock-alert"
        title="集群配置已锁定"
        type="warning"
        show-icon
        :closable="false"
      >安装任务进行中或集群已安装，组件配置当前只读。</el-alert>
      <el-alert v-if="saveError" :title="saveError" type="error" :closable="false" show-icon role="alert" />
      <p v-if="management" class="component-preservation-note">默认保留 PVC/PV、全部 Secret/ConfigMap、宿主机数据及 Helm 记录，以便重装。已安装组件的配置保持只读。</p>

      <ul class="component-group-list" aria-label="Kubemate 组件组">
        <li v-for="group in groups" :key="group.key" class="component-group" :class="{ 'is-unavailable': !group.available }">
          <div class="component-group__header">
            <div class="component-group__identity">
              <div class="component-group__title-line">
                <h3>{{ group.name }}</h3>
                <el-tag size="small" :type="statusType(group.status)">{{ statusLabel(group.status) }}</el-tag>
              </div>
              <p>{{ group.components.map(componentLabel).join('、') }}</p>
              <small v-if="!group.available">脚本待完善，当前版本不可安装。</small>
            </div>
            <el-switch
              v-model="group.enabled"
              :data-testid="`group-switch-${group.key}`"
              :aria-label="`启用 ${group.name}`"
              :disabled="groupReadOnly(group)"
              @change="enabled => initializeNfs(group, enabled)"
            />
          </div>

          <el-form
            v-if="group.key === 'nfs' && group.enabled"
            class="component-nfs-form"
            label-position="top"
            @submit.prevent
          >
            <div class="form-grid">
              <el-form-item class="component-nfs-location" label="NFS 服务器位置" required>
                <el-radio-group v-model="group.config.exports_mode" data-testid="nfs-server-location" :disabled="groupReadOnly(group)" @change="group.config.server_address = ''">
                  <el-radio-button value="managed">集群内部</el-radio-button>
                  <el-radio-button value="external">集群外部</el-radio-button>
                </el-radio-group>
              </el-form-item>
              <el-form-item v-if="group.config.exports_mode === 'managed'" label="NFS 服务器节点" required>
                <el-select v-model="group.config.server_address" data-testid="nfs-server-node" filterable placeholder="请选择集群节点" aria-label="NFS 服务器节点" :disabled="groupReadOnly(group) || nodesLoading || Boolean(nodesError)">
                  <el-option v-for="node in selectableNodes" :key="node.id" :value="node.ip" :label="`${node.hostname}（${node.ip}）`" />
                </el-select>
                <span v-if="nodesError" class="form-error">{{ nodesError }} <el-button link type="primary" :disabled="nodesLoading" @click="loadNodes">重试</el-button></span>
                <span v-else-if="!nodesLoading && !selectableNodes.length" class="field-hint">请先在服务器节点页面添加并保存节点。</span>
              </el-form-item>
              <el-form-item v-else label="NFS 服务器 IP" required>
                <el-input v-model="group.config.server_address" data-testid="nfs-server-ip" placeholder="例如 10.0.0.10" :disabled="groupReadOnly(group)" />
              </el-form-item>
              <el-form-item label="共享目录" required>
                <el-input v-model="group.config.share_path" data-testid="nfs-share-path" :placeholder="defaultNfsRoot" :disabled="groupReadOnly(group)" />
              </el-form-item>
              <el-form-item label="Worker 挂载目录" required>
                <el-input v-model="group.config.worker_mount_path" data-testid="nfs-mount-path" :placeholder="defaultNfsRoot" :disabled="groupReadOnly(group)" />
              </el-form-item>
              <el-form-item label="StorageClass 名称" required>
                <el-input v-model="group.config.storage_class" data-testid="nfs-storage-class" placeholder="nfs-storage" :disabled="groupReadOnly(group)" />
              </el-form-item>
            </div>
            <p v-if="nfsInvalid" class="form-error">启用 NFS 前，请填写完整且有效的 NFS 配置。</p>
          </el-form>

          <MinioResourceForm
            v-if="group.key === 'storage_observability' && group.enabled"
            :config="group.config"
            :errors="minioErrors"
            :disabled="groupReadOnly(group)"
          />
          <RedisPasswordForm
            v-if="group.key === 'redis_sentinel' && group.enabled"
            :config="group.config"
            :disabled="groupReadOnly(group)"
          />
          <div v-if="management" class="component-group__actions">
            <span v-if="groupDirty(group)" class="component-group__pending" role="status">有未保存的配置，请先保存。</span>
            <el-button v-if="['not_installed', 'failed'].includes(group.status)" :data-testid="`install-component-${group.key}`"
              type="primary" plain :disabled="!canOperate(group, 'install')" @click="openOperation(group, 'install')">加装</el-button>
            <template v-if="['installed', 'failed'].includes(group.status)">
              <el-button :data-testid="`reinstall-component-${group.key}`" :disabled="!canOperate(group, 'reinstall')" @click="openOperation(group, 'reinstall')">重装</el-button>
              <el-button :data-testid="`uninstall-component-${group.key}`" type="danger" plain :disabled="!canOperate(group, 'uninstall')" @click="openOperation(group, 'uninstall')">卸载</el-button>
            </template>
            <span v-if="['installing', 'uninstalling', 'reinstalling'].includes(group.status)" role="status">组件任务正在执行，请在任务页查看进度。</span>
          </div>
        </li>
      </ul>
    </template>

    <el-dialog v-model="dialogVisible" :title="`${operationLabel(operation?.action)}组件：${operation?.name || ''}`"
      width="min(34rem, calc(100vw - 2rem))" :close-on-click-modal="false" :close-on-press-escape="!operationPending"
      :show-close="!operationPending" @closed="handleDialogClosed">
      <template v-if="operation">
        <p>将对 {{ operation.name }} 创建独立的{{ operationLabel(operation.action) }}任务，可在任务进度页查看结果。</p>
        <template v-if="operation.action !== 'install'">
          <p>默认保留 PVC/PV、全部 Secret/ConfigMap、宿主机数据及 Helm 记录，以便重装。</p>
          <el-checkbox v-model="clearData" data-testid="clear-component-data" :disabled="operationPending || Boolean(clearDataRestriction)">同时清理所选组件的独占数据</el-checkbox>
          <p v-if="clearDataRestriction" class="component-operation-note">{{ clearDataRestriction }}</p>
          <p v-else class="component-operation-note">清理前会核对数据归属；共享目录或归属不明时会在删除之前拒绝。</p>
        </template>
        <el-form label-position="top" @submit.prevent="confirmOperation">
          <el-form-item :label="`请输入组件标识 ${operation.key} 以确认`">
            <el-input v-model="confirmation" data-testid="component-operation-confirmation" autocomplete="off"
              :aria-label="`输入 ${operation.key} 确认${operationLabel(operation.action)}`" :disabled="operationPending" />
          </el-form-item>
        </el-form>
        <el-alert v-if="operationError" :title="operationError" type="error" :closable="false" role="alert" show-icon />
      </template>
      <template #footer>
        <el-button data-testid="cancel-component-operation" :disabled="operationPending" @click="closeOperation">取消</el-button>
        <el-button data-testid="confirm-component-operation" :type="operation?.action === 'uninstall' ? 'danger' : 'primary'"
          :loading="operationPending" :disabled="!operation || confirmation !== operation.key || operationPending || busy || operationAccepted"
          @click="confirmOperation">确认{{ operationLabel(operation?.action) }}</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { Check, Refresh } from '@element-plus/icons-vue';
import { listComponents, listNodes, operateComponent, updateComponents } from '../api/client';
import { safeErrorMessage } from '../utils/redaction';
import MinioResourceForm from '../components/minio/MinioResourceForm.vue';
import { minioConfigErrors, normalizeMinioConfig } from '../components/minio/minioConfig';
import RedisPasswordForm from '../components/redis/RedisPasswordForm.vue';
import { redisPasswordError } from '../components/redis/redisConfig';

const props = defineProps({
  clusterId: { type: [String, Number], required: true },
  kubernetesWorkDir: { type: String, default: '/data/k8s_install' },
  locked: Boolean,
  management: Boolean,
  busy: Boolean
});
const emit = defineEmits(['next', 'saved', 'job-created']);
const groups = ref([]);
const loading = ref(true);
const saving = ref(false);
const errorMessage = ref('');
const saveError = ref('');
const savedConfiguration = ref({});
const dialogVisible = ref(false);
const operation = ref(null);
const confirmation = ref('');
const clearData = ref(false);
const operationPending = ref(false);
const operationAccepted = ref(false);
const operationError = ref('');
const nodes = ref([]);
const nodesLoading = ref(false);
const nodesError = ref('');
let loadSequence = 0;
let nodesSequence = 0;
let operationSequence = 0;
const configurationBlocked = computed(() => props.busy || (!props.management && props.locked));
const configurationDirty = computed(() => groups.value.some(groupDirty));
const selectableNodes = computed(() => nodes.value.filter(node => !node.is_draft && node.ip));
const defaultNfsRoot = computed(() => `${(props.kubernetesWorkDir || '/data/k8s_install').replace(/\/+$/, '')}/nfs_root`);
const clearDataRestriction = computed(() => ({
  nfs: 'NFS 共享目录不能清空，数据将保留。',
  prometheus: 'Prometheus 本地目录缺少独占归属记录，本期仅支持保留数据卸载或重装。'
})[operation.value?.key] || '');

const nfsGroup = computed(() => groups.value.find((group) => group.key === 'nfs'));
const nfsInvalid = computed(() => {
  const group = nfsGroup.value;
  if (!group?.enabled) return false;
  const config = group.config || {};
  return invalidNfsConfig(config)
    || (config.exports_mode === 'managed' && (nodesLoading.value || Boolean(nodesError.value)
      || !selectableNodes.value.some(node => node.ip === config.server_address)));
});
const minioGroup = computed(() => groups.value.find((group) => group.key === 'storage_observability'));
const minioErrors = computed(() => minioGroup.value?.enabled
  ? minioConfigErrors(minioGroup.value.config) : {});
const minioInvalid = computed(() => Object.keys(minioErrors.value).length > 0);
const redisInvalid = computed(() => groups.value.some(group => group.key === 'redis_sentinel'
  && group.enabled && Boolean(redisPasswordError(group.config))));

onMounted(load);
watch(() => props.clusterId, load);
onBeforeUnmount(() => { loadSequence++; nodesSequence++; operationSequence++; });

async function load() {
  const sequence = ++loadSequence;
  loading.value = true;
  errorMessage.value = '';
  saveError.value = '';
  saving.value = false;
  operationSequence++;
  operationPending.value = false;
  operationAccepted.value = false;
  dialogVisible.value = false;
  resetOperation();
  const targetCluster = props.clusterId;
  const nodeLoad = loadNodes();
  try {
    const payload = await listComponents(targetCluster);
    if (sequence === loadSequence) {
      groups.value = (payload?.groups || []).map(normalizeGroup);
      rememberConfiguration();
    }
  } catch (error) {
    if (sequence === loadSequence) errorMessage.value = safeErrorMessage(error, '组件配置加载失败，请重新加载。');
  } finally {
    await nodeLoad;
    if (sequence === loadSequence) loading.value = false;
  }
}

async function loadNodes() {
  const sequence = ++nodesSequence;
  nodesLoading.value = true;
  nodesError.value = '';
  nodes.value = [];
  try {
    const payload = await listNodes(props.clusterId);
    if (sequence === nodesSequence) nodes.value = Array.isArray(payload) ? payload : payload?.items || [];
  } catch (error) {
    if (sequence === nodesSequence) nodesError.value = safeErrorMessage(error, '集群节点加载失败，请重试。');
  } finally {
    if (sequence === nodesSequence) nodesLoading.value = false;
  }
}

function initializeNfs(group, enabled) {
  if (group.key !== 'nfs' || !enabled) return;
  group.config = {
    server_address: '', share_path: defaultNfsRoot.value, worker_mount_path: defaultNfsRoot.value,
    storage_class: 'nfs-storage', exports_mode: 'managed', ...group.config
  };
}

async function save() {
  if (configurationBlocked.value || loading.value || saving.value || operationPending.value || operationAccepted.value
      || nfsInvalid.value || minioInvalid.value || redisInvalid.value || (props.management && !configurationDirty.value)) return;
  const sequence = loadSequence;
  const targetCluster = props.clusterId;
  saving.value = true;
  saveError.value = '';
  try {
    const saved = await updateComponents(targetCluster, {
      groups: groups.value.map((group) => ({
        key: group.key,
        enabled: group.enabled,
        config: configurationForSave(group)
      }))
    });
    if (sequence !== loadSequence) return;
    groups.value = (saved?.groups || groups.value).map(normalizeGroup);
    rememberConfiguration();
    emit(props.management ? 'saved' : 'next');
  } catch (error) {
    if (sequence === loadSequence) saveError.value = safeErrorMessage(error, '组件配置保存失败，请检查输入后重试。');
  } finally {
    if (sequence === loadSequence) saving.value = false;
  }
}

function configurationForSave(group) {
  if (group.key === 'nfs' && !group.enabled && invalidNfsConfig(group.config)) return {};
  if (group.key === 'redis_sentinel' && (group.config.password === ''
      || !group.enabled && redisPasswordError(group.config))) {
    return { has_password: Boolean(group.config.has_password) };
  }
  return group.config;
}

function normalizeGroup(group) {
  const config = group.key === 'redis_sentinel'
    ? { has_password: Boolean(group.config?.has_password), password: '' }
    : group.key === 'storage_observability'
    ? normalizeMinioConfig(group.config) : { ...(group.config || {}) };
  const normalized = {
    ...group,
    enabled: Boolean(group.enabled),
    components: Array.isArray(group.components) ? group.components : [],
    config
  };
  initializeNfs(normalized, normalized.enabled);
  return normalized;
}

function groupReadOnly(group) {
  return configurationBlocked.value || saving.value || operationPending.value || operationAccepted.value
    || !group.available || !['not_installed', 'failed'].includes(group.status);
}

function fingerprint(group) { return JSON.stringify({ enabled: group.enabled, config: configurationForSave(group) }); }
function rememberConfiguration() { savedConfiguration.value = Object.fromEntries(groups.value.map(group => [group.key, fingerprint(group)])); }
function groupDirty(group) { return savedConfiguration.value[group.key] !== fingerprint(group); }
function canOperate(group, action) {
  if (!props.management || props.busy || loading.value || saving.value || operationPending.value || operationAccepted.value
      || !group.available || groupDirty(group)) return false;
  if (action === 'uninstall') return ['installed', 'failed'].includes(group.status);
  if (!group.enabled) return false;
  if (action === 'reinstall') return ['installed', 'failed'].includes(group.status);
  return ['not_installed', 'failed'].includes(group.status)
    && !(group.key === 'nfs' && nfsInvalid.value) && !(group.key === 'storage_observability' && minioInvalid.value)
    && !(group.key === 'redis_sentinel' && redisInvalid.value);
}
function operationLabel(action) { return { install: '加装', uninstall: '卸载', reinstall: '重装' }[action] || ''; }
function resetOperation() {
  operation.value = null;
  confirmation.value = '';
  clearData.value = false;
  operationError.value = '';
}
function closeOperation() { if (!operationPending.value) { dialogVisible.value = false; resetOperation(); } }
function handleDialogClosed() { if (!dialogVisible.value) resetOperation(); }
function openOperation(group, action) {
  if (!canOperate(group, action)) return;
  resetOperation();
  operation.value = { key: group.key, name: group.name, action };
  dialogVisible.value = true;
}
async function confirmOperation() {
  const selected = operation.value;
  const group = groups.value.find(item => item.key === selected?.key);
  if (!selected || !group || confirmation.value !== selected.key || !canOperate(group, selected.action)) return;
  const sequence = ++operationSequence;
  const targetCluster = props.clusterId;
  const data = { confirmation: selected.key, clear_data: selected.action !== 'install' && !clearDataRestriction.value && clearData.value };
  operationPending.value = true;
  operationError.value = '';
  try {
    const accepted = await operateComponent(targetCluster, selected.key, selected.action, data);
    if (sequence !== operationSequence) return;
    if (!accepted?.job_id) throw new Error('任务响应缺少任务编号，请刷新任务列表确认。');
    operationAccepted.value = true;
    dialogVisible.value = false;
    resetOperation();
    emit('job-created', { ...accepted, cluster_id: targetCluster });
  } catch (error) {
    if (sequence === operationSequence) operationError.value = safeErrorMessage(error, '组件任务创建失败，请刷新后重试。');
  } finally {
    if (sequence === operationSequence) operationPending.value = false;
  }
}

function invalidNfsConfig(config) {
  return !isIpv4(config.server_address) || !isSafePath(config.share_path)
    || !isSafePath(config.worker_mount_path) || !isKubernetesName(config.storage_class)
    || !['managed', 'external'].includes(config.exports_mode);
}

function statusLabel(status) {
  return {
    not_installed: '未安装', installing: '安装中', uninstalling: '卸载中', reinstalling: '重装中', installed: '已安装', failed: props.management ? '执行失败' : '安装失败'
  }[status] || '未知状态';
}

function statusType(status) {
  return { installed: 'success', installing: 'warning', uninstalling: 'warning', reinstalling: 'warning', failed: 'danger' }[status] || 'info';
}

function componentLabel(component) {
  return {
    nfs_exports: 'NFS exports', nfs_provisioner: 'NFS Provisioner', worker_mount: 'Worker 挂载',
    kubemate_ui: 'Kubemate UI', metrics_server: 'Metrics Server', redis_sentinel: 'Redis Sentinel',
    openebs: 'OpenEBS', minio: 'MinIO', loki: 'Loki', alloy: 'Alloy', traefik: 'Traefik', prometheus: 'Prometheus'
  }[component] || component;
}

function isIpv4(value) {
  if (typeof value !== 'string') return false;
  const parts = value.split('.');
  return parts.length === 4 && parts.every((part) => /^\d{1,3}$/.test(part) && Number(part) <= 255);
}

function isSafePath(value) {
  return typeof value === 'string' && value.startsWith('/') && !value.includes('//')
    && !value.split('/').some((part) => part === '.' || part === '..');
}

function isKubernetesName(value) {
  return typeof value === 'string' && /^[a-z0-9](?:[-a-z0-9]*[a-z0-9])?$/.test(value) && value.length <= 63;
}
</script>

<style scoped>
.component-preservation-note, .component-operation-note { color: var(--kf-muted); line-height: 1.65; }
.component-group__actions { display: flex; align-items: center; justify-content: flex-end; flex-wrap: wrap; gap: .75rem; margin-top: 1rem; }
.component-group__actions .el-button + .el-button { margin-left: 0; }
.component-group__pending { margin-right: auto; color: var(--kf-muted); }
@media (max-width: 640px) {
  .component-group__actions { justify-content: flex-start; }
  .component-group__pending { width: 100%; }
  .kubemate-components-view .section-heading { align-items: flex-start; flex-wrap: wrap; gap: 1rem; }
}
</style>
