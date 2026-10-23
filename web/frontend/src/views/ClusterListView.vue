<template>
  <section class="page-view cluster-list-view">
    <header class="page-header">
      <div>
        <h1>{{ mode === 'recovery' ? '集群恢复及重置' : mode === 'install' ? '集群安装' : '集群配置' }}</h1>
        <p>{{ mode === 'recovery' ? '选择集群，查看维护记录并执行远程重置。' : mode === 'install' ? '查看预检查和安装任务状态。' : '维护集群信息、服务器节点和 Kubemate 配置。' }}</p>
      </div>
      <div class="page-actions">
        <el-button
          data-testid="refresh-clusters"
          :icon="Refresh"
          :loading="loading"
          @click="loadClusters"
        >
          刷新
        </el-button>
        <RouterLink
          v-if="mode === 'config'"
          data-testid="create-cluster"
          class="el-button el-button--primary"
          :class="{ 'is-disabled': loading }"
          :aria-disabled="String(loading)"
          :tabindex="loading ? -1 : undefined"
          :to="{ name: 'cluster-config-workspace', params: { clusterId: 'new', stage: 'cluster-info' } }"
          @click="loading && $event.preventDefault()"
        >
          <Plus aria-hidden="true" />
          新建集群
        </RouterLink>
      </div>
    </header>

    <section v-if="loading" class="cluster-list-loading" aria-busy="true" aria-label="正在加载集群">
      <el-skeleton :rows="4" animated />
    </section>

    <section v-else-if="errorMessage" class="state-panel state-panel--error" role="alert">
      <WarningFilled aria-hidden="true" />
      <div>
        <h2>集群加载失败</h2>
        <p>{{ errorMessage }}</p>
      </div>
      <el-button data-testid="retry-clusters" :icon="Refresh" @click="loadClusters">重新加载</el-button>
    </section>

    <section v-else-if="clusters.length === 0" class="state-panel state-panel--empty" role="status">
      <Box aria-hidden="true" />
      <div>
        <h2>还没有集群</h2>
        <p>创建首个集群后，部署状态和下一步操作会显示在这里。</p>
      </div>
    </section>

    <div v-else class="cluster-table-wrap">
      <table class="cluster-table">
        <thead>
          <tr>
            <th scope="col">集群</th>
            <th scope="col">Kubernetes</th>
            <th scope="col">节点</th>
            <th scope="col">部署状态</th>
            <th scope="col">更新时间</th>
            <th scope="col"><span class="visually-hidden">操作</span></th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="cluster in clusters" :key="cluster.id" class="cluster-row">
            <td>
              <RouterLink
                class="cluster-name"
                :to="workspaceRoute(cluster, 'cluster-info')"
              >
                {{ cluster.name || `集群 ${cluster.id}` }}
              </RouterLink>
              <small>{{ cluster.description || '未填写说明' }}</small>
            </td>
            <td>{{ cluster.k8s_version || '-' }}</td>
            <td>{{ cluster.node_count ?? '-' }}</td>
            <td>
              <span class="status-label" :class="`status-label--${presentation(cluster).tone}`">
                <component :is="presentation(cluster).icon" aria-hidden="true" />
                {{ presentation(cluster).statusText }}
              </span>
            </td>
            <td>{{ formatUpdatedAt(cluster.updated_at) }}</td>
            <td class="cluster-row__action-cell">
              <div class="cluster-row__actions">
                <RouterLink
                  v-if="mode === 'install'"
                  data-testid="install-cluster-detail"
                  class="cluster-row__action cluster-row__detail-action"
                  :to="{ name: 'install-overview', params: { clusterId: String(cluster.id) } }"
                >
                  详情
                </RouterLink>
                <RouterLink
                  v-if="presentation(cluster).to"
                  class="cluster-row__action"
                  :to="presentation(cluster).to"
                >
                  {{ presentation(cluster).actionText }}
                  <ArrowRight aria-hidden="true" />
                </RouterLink>
                <span
                  v-else
                  class="cluster-row__action is-disabled"
                  aria-disabled="true"
                  title="当前任务信息尚未就绪"
                >
                  {{ presentation(cluster).actionText }}
                </span>
              </div>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
  </section>
</template>

<script setup>
import { onMounted, ref, watch } from 'vue';
import { RouterLink } from 'vue-router';
import {
  ArrowRight,
  Box,
  CircleCheckFilled,
  Clock,
  EditPen,
  Plus,
  Refresh,
  WarningFilled
} from '@element-plus/icons-vue';

import { listClusters, listJobs } from '../api/client';
import { safeErrorMessage } from '../utils/redaction';

const props = defineProps({
  mode: { type: String, default: 'config', validator: (value) => ['config', 'install', 'recovery'].includes(value) }
});

const validStages = new Set(['cluster-info', 'nodes', 'components', 'precheck']);
const componentJobTypes = ['component_install', 'component_uninstall', 'component_reinstall', 'component_deploy'];
const clusters = ref([]);
const loading = ref(true);
const errorMessage = ref('');
let loadSequence = 0;

onMounted(loadClusters);
watch(() => props.mode, loadClusters);

function normalizeList(payload) {
  if (Array.isArray(payload)) return payload;
  if (payload && Array.isArray(payload.items)) return payload.items;
  if (payload && Array.isArray(payload.data)) return payload.data;
  return [];
}

async function loadClusters() {
  const sequence = ++loadSequence;
  const mode = props.mode;
  loading.value = true;
  errorMessage.value = '';
  try {
    const listed = normalizeList(await listClusters());
    const enriched = await Promise.all(listed.map((cluster) => enrichClusterStatus(cluster, mode)));
    if (sequence === loadSequence) clusters.value = enriched;
  } catch (error) {
    if (sequence === loadSequence) {
      clusters.value = [];
      errorMessage.value = safeErrorMessage(error);
    }
  } finally {
    if (sequence === loadSequence) loading.value = false;
  }
}

async function enrichClusterStatus(cluster, mode) {
  try {
    const jobs = normalizeList(await listJobs(cluster.id))
      .slice()
      .sort((left, right) => Number(right.id || 0) - Number(left.id || 0));
    if (mode === 'recovery') {
      return { ...cluster, recovery_running: jobs.some((job) => ['precheck', 'install', ...componentJobTypes, 'reset', 'restore', 'etcd_import'].includes(job.job_type)
        && ['pending', 'running'].includes(job.status)), latest_reset: jobs.find((job) => job.job_type === 'reset') };
    }
    const install = jobs.find((job) => ['install', ...componentJobTypes].includes(job.job_type));
    if (install) {
      if (['pending', 'running'].includes(install.status)) {
        return { ...cluster, status: 'installing', active_job_id: install.id };
      }
      if (['failed', 'interrupted', 'canceled'].includes(install.status)) {
        return { ...cluster, status: 'install_failed', active_job_id: null, latest_job_id: install.id };
      }
      if (['success', 'partial_success'].includes(install.status)) {
        return { ...cluster, status: 'installed', active_job_id: null, latest_job_id: install.id };
      }
    }
    const precheck = jobs.find((job) => job.job_type === 'precheck');
    if (precheck?.status === 'success') {
      return { ...cluster, status: 'precheck_passed', active_job_id: null, latest_job_id: precheck.id };
    }
  } catch (error) {
    // Keep the cluster list usable if historical task lookup is temporarily unavailable.
  }
  return cluster;
}

function workspaceRoute(cluster, fallbackStage) {
  if (props.mode === 'recovery') return { name: 'recovery-overview', params: { clusterId: String(cluster.id) } };
  if (props.mode === 'install') {
    return { name: 'install-overview', params: { clusterId: String(cluster.id) } };
  }
  const requestedStage = cluster.current_stage;
  const stage = validStages.has(requestedStage) ? requestedStage : fallbackStage;
  return {
    name: 'cluster-config-workspace',
    params: { clusterId: String(cluster.id), stage }
  };
}

function fixedWorkspaceRoute(cluster, stage) {
  if (props.mode === 'install') {
    return { name: 'install-overview', params: { clusterId: String(cluster.id) } };
  }
  return {
    name: 'cluster-config-workspace',
    params: { clusterId: String(cluster.id), stage }
  };
}

function jobRoute(cluster) {
  const jobId = cluster.active_job_id ?? cluster.latest_job_id ?? cluster.job_id;
  if (jobId === undefined || jobId === null || jobId === '') return null;
  return { name: 'cluster-job-execution', params: { clusterId: String(cluster.id), jobId: String(jobId) } };
}

function presentation(cluster) {
  const status = cluster.status || 'draft';
  if (props.mode === 'recovery') {
    const failed = ['failed', 'interrupted'].includes(cluster.latest_reset?.status);
    return {
      actionText: '恢复及重置',
      icon: cluster.recovery_running ? Clock : failed ? WarningFilled : CircleCheckFilled,
      statusText: cluster.recovery_running ? '任务执行中' : failed ? '最近重置未完成' : cluster.latest_reset?.status === 'success' ? '重置已完成' : '查看维护状态',
      tone: cluster.recovery_running ? 'running' : failed ? 'error' : 'ready',
      to: workspaceRoute(cluster, 'cluster-info')
    };
  }
  if (props.mode === 'config') {
    const locked = cluster.configuration_locked || ['installed', 'resetting', 'reset_failed'].includes(status);
    return {
      actionText: locked ? '查看只读配置' : '继续配置',
      icon: locked ? CircleCheckFilled : EditPen,
      statusText: locked ? '配置已锁定' : '配置未完成',
      tone: locked ? 'success' : 'incomplete',
      to: fixedWorkspaceRoute(cluster, 'cluster-info')
    };
  }
  if (['precheck_passed', 'precheck_success'].includes(status)) {
    return {
      actionText: '查看进度',
      icon: CircleCheckFilled,
      statusText: '预检查通过',
      tone: 'ready',
      to: jobRoute(cluster)
    };
  }
  if (['installing', 'running'].includes(status)) {
    return {
      actionText: '查看进度',
      icon: Clock,
      statusText: '正在安装',
      tone: 'running',
      to: jobRoute(cluster)
    };
  }
  if (['install_failed', 'failed'].includes(status)) {
    return {
      actionText: '查看失败原因',
      icon: WarningFilled,
      statusText: '安装失败',
      tone: 'error',
      to: jobRoute(cluster)
    };
  }
  if (['installed', 'success'].includes(status)) {
    return {
      actionText: '查看执行记录',
      icon: CircleCheckFilled,
      statusText: '安装成功',
      tone: 'success',
      to: jobRoute(cluster)
    };
  }
  return {
    actionText: '查看安装状态',
    icon: EditPen,
    statusText: '配置未完成',
    tone: 'incomplete',
    to: workspaceRoute(cluster, 'cluster-info')
  };
}

function formatUpdatedAt(value) {
  if (!value) return '-';
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return '-';
  return new Intl.DateTimeFormat('zh-CN', {
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    hour12: false
  }).format(date);
}
</script>

<style scoped>
.cluster-row__actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: flex-end;
  gap: 8px 16px;
}
</style>
