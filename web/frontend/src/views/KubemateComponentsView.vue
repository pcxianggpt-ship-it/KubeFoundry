<template>
  <section class="kubemate-components-view">
    <div class="section-heading">
      <div>
        <p class="section-kicker">{{ management ? 'Kubemate 组件' : '03 / Kubemate 组件' }}</p>
        <h2>{{ management ? '组件配置与部署' : 'Kubemate 组件配置' }}</h2>
        <p class="component-stage-intro">{{ management ? '可在卡片上单独卸载或重装组件，也可通过顶部「部署」提交多项变更。' : '选择要在 Kubernetes 基础安装后部署的组件组。' }}</p>
      </div>
      <el-button
        v-if="!management"
        data-testid="save-components"
        type="primary"
        :icon="Check"
        :disabled="configurationBlocked || loading || saving || operationPending || operationAccepted || nfsInvalid || minioInvalid || redisInvalid || (management && !configurationDirty)"
        :loading="saving"
        @click="save"
      >保存并下一步</el-button>
      <el-button v-else data-testid="deploy-components" type="primary" :icon="Check"
        :disabled="deploymentBlocked || dialogVisible || !pendingChanges.length || batchConfigurationInvalid"
        :loading="operationPending" @click="openDeployment">部署<span v-if="pendingChanges.length">（{{ pendingChanges.length }} 项变更）</span></el-button>
    </div>

    <el-skeleton v-if="loading" class="component-skeleton" :rows="8" animated aria-label="正在加载组件配置" />

    <section v-else-if="errorMessage" class="inline-error" role="alert">
      <span>{{ errorMessage }}</span>
      <el-button :icon="Refresh" @click="load(true)">重新加载</el-button>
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
      <el-alert v-if="draftWarning" :title="draftWarning" type="warning" :closable="false" show-icon />
      <p v-if="management" class="component-preservation-note">默认保留数据。部署前会分别列出待部署、待卸载及待重装组件，确认后才保存配置并执行。</p>
      <p v-if="management && !pendingChanges.length" class="component-preservation-note" role="status">组件配置与当前部署一致，暂无待执行变更。</p>

      <ul class="component-group-list" aria-label="Kubemate 组件组">
        <li v-for="group in groups" :key="group.key" class="component-group" :class="{ 'is-unavailable': !group.available }">
          <div class="component-group__header">
            <div class="component-group__identity">
              <div class="component-group__title-line">
                <h3>{{ group.name }}</h3>
                <el-tag size="small" :type="statusType(group.status)">{{ statusLabel(group.status) }}</el-tag>
              </div>
              <p v-if="group.key === 'nfs'">{{ componentLabel('nfs_provisioner', group.component_versions?.nfs_provisioner) }}</p>
              <p v-else>{{ group.components.map(component => componentLabel(component, group.component_versions?.[component])).join('、') }}</p>
              <small v-if="!group.available">脚本待完善，当前版本不可安装。</small>
            </div>
            <el-switch
              v-model="group.enabled"
              :data-testid="`group-switch-${group.key}`"
              :aria-label="`启用 ${group.name}`"
              :disabled="groupSelectionReadOnly(group)"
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
            <details v-if="group.config.exports_mode === 'external'" class="nfs-address-help">
              <summary>如何确认 NAS 地址和共享目录？</summary>
              <p>如果已有服务器挂载了 NAS，在该服务器上执行：</p>
              <pre><code>findmnt -t nfs,nfs4 -o TARGET,SOURCE,FSTYPE</code></pre>
              <p>例如，某台 Worker 上显示 <code>/data  10.0.0.10:/export/nfs  nfs4</code>，填入以下内容：</p>
              <ul>
                <li>NFS 服务器 IP：<code>10.0.0.10</code>（<code>SOURCE</code> 中的 NAS 地址）</li>
                <li>共享目录：<code>/export/nfs</code>（<code>SOURCE</code> 中的 NAS 导出路径）</li>
                <li>Worker 挂载目录：<code>/data</code>（<code>TARGET</code>，复用各 Worker 上相同来源的挂载时填写）</li>
              </ul>
              <p>如果只有初始服务器挂载了 NAS，可用它确认 NAS 来源。Worker 的挂载目录请按各 Worker 的实际情况填写。</p>
              <p>如果还未挂载，请在 NAS 管理界面查看 NFS 共享配置，或向存储管理员确认 NAS 服务 IPv4、导出路径及集群节点访问权限。为 Worker 选择一个各节点均未占用的空目录，部署时会执行挂载。</p>
            </details>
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
            <span class="component-group__pending" role="status">{{ operationLabel(actionFor(group)) }}<span v-if="configChanged(group) && actionFor(group) === 'reinstall'"> · 配置已修改</span></span>
            <el-checkbox v-if="['installed', 'failed'].includes(group.status) && group.enabled" :model-value="requestedReinstalls.includes(group.key)"
              :data-testid="`request-reinstall-${group.key}`" :disabled="groupSelectionReadOnly(group)" @change="value => requestReinstall(group.key, value)">加入批量重装</el-checkbox>
            <span v-if="group.key === 'redis_sentinel' && ['installed', 'failed'].includes(group.status)" class="component-operation-note">已部署 Redis 的密码保持不变。</span>
            <span v-if="['installing', 'uninstalling', 'reinstalling'].includes(group.status)" role="status">组件任务正在执行，请在任务页查看进度。</span>
            <template v-if="supportsLifecycle(group)">
              <el-button size="small" type="danger" plain :data-testid="`uninstall-component-${group.key}`"
                :aria-label="`卸载 ${group.name}`" :disabled="deploymentBlocked || groupSelectionReadOnly(group)"
                @click="openGroupOperation(group, 'uninstall')">卸载</el-button>
              <el-button size="small" :data-testid="`reinstall-component-${group.key}`"
                :aria-label="`重装 ${group.name}`" :disabled="deploymentBlocked || groupSelectionReadOnly(group) || invalidReinstallConfig(group)"
                @click="openGroupOperation(group, 'reinstall')">重装</el-button>
            </template>
          </div>
        </li>
      </ul>
    </template>

    <ComponentDeploymentDialog v-if="management" v-model="dialogVisible" :changes="confirmedChanges" :pending="operationPending"
      :single-action="singleAction" :disabled="busy || operationAccepted" :conflict="operationConflict"
      :error="operationError" @confirm="confirmDeployment" />
  </section>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { Check, Refresh } from '@element-plus/icons-vue';
import { deployComponents, listComponents, listNodes, updateComponents } from '../api/client';
import { safeErrorMessage } from '../utils/redaction';
import MinioResourceForm from '../components/minio/MinioResourceForm.vue';
import { minioConfigErrors, normalizeMinioConfig } from '../components/minio/minioConfig';
import RedisPasswordForm from '../components/redis/RedisPasswordForm.vue';
import { redisPasswordError } from '../components/redis/redisConfig';
import ComponentDeploymentDialog from '../components/deployment/ComponentDeploymentDialog.vue';
import { componentAction, dataClearRestriction, operationLabel } from '../components/deployment/componentChanges';

const props = defineProps({
  clusterId: { type: [String, Number], required: true },
  kubernetesWorkDir: { type: String, default: '/data/k8s_install' },
  locked: Boolean,
  management: Boolean,
  busy: Boolean,
  refreshVersion: Number
});
const emit = defineEmits(['next', 'saved', 'job-created']);
const groups = ref([]);
const loading = ref(true);
const saving = ref(false);
const errorMessage = ref('');
const saveError = ref('');
const draftWarning = ref('');
const savedConfiguration = ref({});
const dialogVisible = ref(false);
const configurationVersion = ref(null);
const confirmedChanges = ref([]);
const singleAction = ref('');
const requestedReinstalls = ref([]);
const operationPending = ref(false);
const operationAccepted = ref(false);
const operationError = ref('');
const operationConflict = ref(false);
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
const deploymentBlocked = computed(() => configurationBlocked.value || loading.value || saving.value || operationPending.value
  || operationAccepted.value || configurationVersion.value == null);
const pendingChanges = computed(() => groups.value.filter(group => actionFor(group)).map(group => ({
  key: group.key, name: group.name, action: actionFor(group), expected_status: group.status,
  enabled: group.enabled, config: configurationForSave(group), config_changed: configChanged(group)
})));

const nfsGroup = computed(() => groups.value.find((group) => group.key === 'nfs'));
const nfsInvalid = computed(() => {
  const group = nfsGroup.value;
  return Boolean(group?.enabled && requiresConfiguration(group) && invalidReinstallConfig(group));
});
const minioGroup = computed(() => groups.value.find((group) => group.key === 'storage_observability'));
const minioErrors = computed(() => minioGroup.value?.enabled && requiresConfiguration(minioGroup.value)
  ? minioConfigErrors(minioGroup.value.config) : {});
const minioInvalid = computed(() => Object.keys(minioErrors.value).length > 0);
const redisInvalid = computed(() => groups.value.some(group => group.key === 'redis_sentinel'
  && group.enabled && requiresConfiguration(group) && Boolean(redisPasswordError(group.config))));
const batchConfigurationInvalid = computed(() => nfsInvalid.value || minioInvalid.value || redisInvalid.value);

onMounted(() => load());
watch(() => props.clusterId, () => load());
watch(() => props.refreshVersion, () => { if (!operationPending.value) load(true); });
onBeforeUnmount(() => { loadSequence++; nodesSequence++; operationSequence++; });

async function load(preserveDrafts = false) {
  const previousConfiguration = savedConfiguration.value;
  const drafts = new Map(preserveDrafts ? groups.value.filter(groupDirty).map(group => [group.key, group]) : []);
  const sequence = ++loadSequence;
  loading.value = true;
  errorMessage.value = '';
  saveError.value = '';
  saving.value = false;
  operationSequence++;
  operationPending.value = false;
  operationAccepted.value = false;
  dialogVisible.value = false;
  confirmedChanges.value = [];
  singleAction.value = '';
  if (!preserveDrafts) requestedReinstalls.value = [];
  operationError.value = '';
  operationConflict.value = false;
  draftWarning.value = '';
  configurationVersion.value = null;
  const targetCluster = props.clusterId;
  const nodeLoad = loadNodes();
  try {
    const payload = await listComponents(targetCluster);
    if (sequence === loadSequence) {
      configurationVersion.value = Number.isSafeInteger(payload?.configurationVersion) ? payload.configurationVersion : null;
      if (props.management && configurationVersion.value == null) throw new Error('组件配置版本缺失，请重新加载后再部署。');
      groups.value = (payload?.groups || []).map(normalizeGroup);
      rememberConfiguration();
      const conflicts = [];
      for (const group of groups.value) {
        const draft = drafts.get(group.key);
        if (!draft) continue;
        if (draft.status !== group.status || previousConfiguration[group.key] !== savedConfiguration.value[group.key]) {
          conflicts.push(group.name);
          continue;
        }
        group.enabled = draft.enabled;
        group.config = draft.config;
      }
      if (conflicts.length) draftWarning.value = `${conflicts.join('、')} 的配置或状态有变化，已加载最新信息，请重新核对。`;
      requestedReinstalls.value = requestedReinstalls.value.filter(key => groups.value.some(group =>
        group.key === key && supportsLifecycle(group) && previousConfiguration[key] === savedConfiguration.value[key]));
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
  if (props.management) return groupSelectionReadOnly(group)
    || (group.key === 'redis_sentinel' && ['installed', 'failed'].includes(group.status));
  return configurationBlocked.value || saving.value || operationPending.value || operationAccepted.value
    || !group.available || !['not_installed', 'failed'].includes(group.status);
}

function groupSelectionReadOnly(group) {
  if (!props.management) return groupReadOnly(group);
  return configurationBlocked.value || loading.value || saving.value || operationPending.value || operationAccepted.value
    || dialogVisible.value || !group.available || !['not_installed', 'installed', 'failed'].includes(group.status);
}

function fingerprint(group) { return JSON.stringify({ enabled: group.enabled, config: configurationForSave(group) }); }
function rememberConfiguration() { savedConfiguration.value = Object.fromEntries(groups.value.map(group => [group.key, fingerprint(group)])); }
function groupDirty(group) { return savedConfiguration.value[group.key] !== fingerprint(group); }
function configChanged(group) {
  const saved = savedConfiguration.value[group.key];
  return saved != null && JSON.stringify(JSON.parse(saved).config) !== JSON.stringify(configurationForSave(group));
}
function actionFor(group) { return componentAction(group, configChanged(group), requestedReinstalls.value.includes(group.key)); }
function requestReinstall(key, selected) {
  requestedReinstalls.value = selected ? [...new Set([...requestedReinstalls.value, key])]
    : requestedReinstalls.value.filter(value => value !== key);
}
function requiresConfiguration(group) { return !props.management || ['install', 'reinstall'].includes(actionFor(group)); }
function supportsLifecycle(group) { return group.available && ['installed', 'failed'].includes(group.status); }

function invalidReinstallConfig(group) {
  const config = group.config;
  if (group.key === 'nfs') {
    return invalidNfsConfig(config)
      || (config.exports_mode === 'managed' && (nodesLoading.value || Boolean(nodesError.value)
        || !selectableNodes.value.some(node => node.ip === config.server_address)));
  }
  if (group.key === 'storage_observability') return Object.keys(minioConfigErrors(config)).length > 0;
  if (group.key === 'redis_sentinel') return Boolean(redisPasswordError(config));
  return false;
}

function openDeployment() {
  if (!props.management || deploymentBlocked.value || dialogVisible.value || !pendingChanges.value.length || batchConfigurationInvalid.value) return;
  openConfirmation(pendingChanges.value);
}

function openGroupOperation(group, action) {
  if (!props.management || deploymentBlocked.value || groupSelectionReadOnly(group) || !supportsLifecycle(group)) return;
  const reinstall = action === 'reinstall';
  if (reinstall && invalidReinstallConfig(group)) return;
  openConfirmation([{
    key: group.key, name: group.name, action, expected_status: group.status, enabled: reinstall,
    config: reinstall ? configurationForSave({ ...group, enabled: true }) : null,
    config_changed: reinstall && configChanged(group)
  }], action);
}

function openConfirmation(changes, action = '') {
  confirmedChanges.value = JSON.parse(JSON.stringify(changes));
  singleAction.value = action;
  operationError.value = '';
  operationConflict.value = false;
  dialogVisible.value = true;
}

async function confirmDeployment(clearFlags) {
  if (!props.management || !dialogVisible.value || deploymentBlocked.value || !confirmedChanges.value.length
      || operationConflict.value || (!singleAction.value && batchConfigurationInvalid.value)) return;
  const directAction = singleAction.value;
  const target = directAction && groups.value.find(group => group.key === confirmedChanges.value[0].key);
  if (directAction === 'reinstall' && invalidReinstallConfig(target)) return;
  const sequence = ++operationSequence;
  const targetCluster = props.clusterId;
  const data = { configuration_version: configurationVersion.value, confirmed: true,
    changes: confirmedChanges.value.map(({ key, action, expected_status, enabled, config }) => ({
      key, action, expected_status, enabled, config,
      clear_data: !directAction && action !== 'install' && !dataClearRestriction(key) && Boolean(clearFlags[key])
    })) };
  operationPending.value = true;
  operationError.value = '';
  try {
    const accepted = await deployComponents(targetCluster, data);
    if (sequence !== operationSequence) return;
    if (!accepted?.job_id) throw new Error('任务响应缺少任务编号，请刷新任务列表确认。');
    const preserveDrafts = Boolean(target && groups.value.some(group => group.key !== target.key
      && (groupDirty(group) || requestedReinstalls.value.includes(group.key))));
    if (preserveDrafts) {
      const { enabled, config } = confirmedChanges.value[0];
      Object.assign(target, normalizeGroup({ ...target, enabled,
        config: config ?? JSON.parse(savedConfiguration.value[target.key]).config,
        status: directAction === 'reinstall' ? 'reinstalling' : 'uninstalling' }));
      savedConfiguration.value[target.key] = fingerprint(target);
      requestReinstall(target.key, false);
    } else {
      groups.value.filter(group => group.key === 'redis_sentinel').forEach(group => { group.config.password = ''; });
    }
    operationAccepted.value = true;
    dialogVisible.value = false;
    confirmedChanges.value = [];
    emit('job-created', { ...accepted, cluster_id: targetCluster, ...(preserveDrafts && { preserve_drafts: true }) });
  } catch (error) {
    if (sequence === operationSequence) {
      operationConflict.value = error.status === 409;
      operationError.value = safeErrorMessage(error, '组件任务创建失败，请刷新后重试。');
    }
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

function componentLabel(component, version) {
  const name = {
    nfs_exports: 'NFS exports', nfs_provisioner: 'NFS Provisioner', worker_mount: 'Worker 挂载',
    kubemate_ui: 'Kubemate UI', metrics_server: 'Metrics Server', redis_sentinel: 'Redis Sentinel',
    openebs: 'OpenEBS', minio: 'MinIO', loki: 'Loki', alloy: 'Alloy', traefik: 'Traefik', prometheus: 'Prometheus'
  }[component] || component;
  if (['nfs_exports', 'worker_mount'].includes(component)) return name;
  if (!version) return `${name}（版本待确认）`;
  return `${name} ${/^v?\d/.test(version) ? `v${version.replace(/^v/, '')}` : version}`;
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
.nfs-address-help { color: var(--kf-muted); font-size: .875rem; line-height: 1.65; overflow-wrap: anywhere; }
.nfs-address-help summary { cursor: pointer; }
.nfs-address-help p, .nfs-address-help pre, .nfs-address-help ul { margin: .5rem 0; }
.nfs-address-help pre { white-space: pre-wrap; }
.nfs-address-help ul { padding-inline-start: 1.5rem; }
.component-group__actions { display: flex; align-items: center; justify-content: flex-end; flex-wrap: wrap; gap: .75rem; margin-top: 1rem; }
.component-group__actions .el-button + .el-button { margin-left: 0; }
.component-group__pending { margin-right: auto; color: var(--kf-muted); }
@media (max-width: 640px) {
  .component-group__actions { justify-content: flex-start; }
  .component-group__pending { width: 100%; }
  .kubemate-components-view .section-heading { align-items: flex-start; flex-wrap: wrap; gap: 1rem; }
}
</style>
