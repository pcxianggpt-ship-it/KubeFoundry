<template>
  <section class="page-view component-management-view">
    <header class="page-header">
      <div><p class="page-eyebrow">Kubemate 组件管理</p><h1>{{ cluster?.name || 'Kubemate 组件管理' }}</h1><p>管理集群组件配置与部署任务。</p></div>
      <div class="page-actions">
        <el-button :icon="Refresh" :loading="loading" data-testid="refresh-component-management" @click="load(true)">刷新</el-button>
        <RouterLink class="el-button" :to="overviewRoute">返回集群安装</RouterLink>
      </div>
    </header>
    <el-skeleton v-if="loading && !cluster" :rows="7" animated aria-label="正在加载组件管理状态" />
    <section v-if="errorMessage" class="state-panel state-panel--error" role="alert">
      <WarningFilled aria-hidden="true" /><div><h2>组件管理状态加载失败</h2><p>{{ errorMessage }}</p></div>
      <el-button :icon="Refresh" @click="load(true)">重新加载</el-button>
    </section>
    <template v-if="cluster">
      <section v-if="activeJob" class="inline-state" role="status">
        <Clock aria-hidden="true" /><div><strong>集群有任务正在执行，组件配置和操作暂不可用。</strong><p>任务结束后刷新此页。</p></div>
        <RouterLink class="el-button" data-testid="active-component-job" :to="jobRoute(activeJob)"
          :target="draftsRetained ? '_blank' : undefined" rel="noopener">查看当前任务</RouterLink>
      </section>
      <p v-if="savedMessage" class="component-management-feedback" role="status">{{ savedMessage }}</p>
      <el-alert v-if="navigationError" :title="navigationError" type="error" :closable="false" show-icon role="alert" />
      <KubemateComponentsView :key="clusterId" :cluster-id="clusterId" :kubernetes-work-dir="cluster.kubernetes_work_dir"
        :locked="cluster.configuration_locked" :busy="loading || Boolean(errorMessage) || Boolean(activeJob)"
        :refresh-version="componentRefreshVersion" management @saved="configurationSaved" @job-created="openCreatedJob" />
    </template>
  </section>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { Clock, Refresh, WarningFilled } from '@element-plus/icons-vue';
import { RouterLink, useRoute, useRouter } from 'vue-router';
import { getCluster, listJobs } from '../api/client';
import { safeErrorMessage } from '../utils/redaction';
import KubemateComponentsView from './KubemateComponentsView.vue';

const route = useRoute();
const router = useRouter();
const clusterId = computed(() => String(route.params.clusterId));
const cluster = ref(null);
const jobs = ref([]);
const loading = ref(true);
const errorMessage = ref('');
const savedMessage = ref('');
const navigationError = ref('');
const componentRefreshVersion = ref(0);
const draftsRetained = ref(false);
let loadSequence = 0;
const blockingTypes = new Set(['install', 'component_install', 'component_uninstall', 'component_reinstall', 'component_deploy', 'precheck', 'reset', 'restore', 'etcd_import', 'node_test']);
const activeJob = computed(() => jobs.value.find(job => blockingTypes.has(job.job_type) && ['pending', 'running'].includes(job.status)) || null);
const overviewRoute = computed(() => ({ name: 'install-overview', params: { clusterId: clusterId.value } }));

onMounted(() => load());
watch(clusterId, () => load());
onBeforeUnmount(() => { loadSequence++; });

async function load(preserveEditor = false) {
  const sequence = ++loadSequence;
  const targetCluster = clusterId.value;
  loading.value = true;
  errorMessage.value = '';
  savedMessage.value = '';
  navigationError.value = '';
  if (!preserveEditor) {
    cluster.value = null;
    jobs.value = [];
    draftsRetained.value = false;
  }
  try {
    const [clusterPayload, jobsPayload] = await Promise.all([getCluster(targetCluster), listJobs(targetCluster)]);
    if (sequence !== loadSequence) return;
    const latestCluster = clusterPayload?.data || clusterPayload;
    if (!latestCluster) throw new Error('集群信息为空，请重新加载。');
    cluster.value = latestCluster;
    const items = Array.isArray(jobsPayload) ? jobsPayload : jobsPayload?.items || [];
    jobs.value = items.filter(job => job.cluster_id == null || String(job.cluster_id) === targetCluster)
      .slice().sort((left, right) => Number(right.id) - Number(left.id));
    if (preserveEditor && !activeJob.value) {
      draftsRetained.value = false;
      componentRefreshVersion.value++;
    }
  } catch (error) {
    if (sequence === loadSequence) errorMessage.value = safeErrorMessage(error, '无法读取集群或任务状态，组件操作暂不可用。');
  } finally {
    if (sequence === loadSequence) loading.value = false;
  }
}

function configurationSaved() { savedMessage.value = '组件配置已保存，可核对变更后部署。'; }
function jobRoute(job) {
  return { name: ['reset', 'restore', 'etcd_import'].includes(job.job_type) ? 'recovery-job-execution' : 'cluster-job-execution',
    params: { clusterId: clusterId.value, jobId: String(job.id) } };
}
async function openCreatedJob(accepted) {
  if (String(accepted.cluster_id) !== clusterId.value) return;
  if (accepted.preserve_drafts) {
    loadSequence++;
    loading.value = false;
    draftsRetained.value = true;
    jobs.value = [{ id: accepted.job_id, job_type: 'component_deploy', status: 'pending' }, ...jobs.value];
    return;
  }
  const targetCluster = clusterId.value;
  try {
    await router.push({ name: 'cluster-job-execution', params: { clusterId: targetCluster, jobId: String(accepted.job_id) } });
  } catch (error) {
    if (targetCluster === clusterId.value) navigationError.value = safeErrorMessage(error, '任务已创建，请刷新页面后通过当前任务入口查看。');
  }
}
</script>

<style scoped>
.component-management-view .inline-state { margin-bottom: 1.5rem; }
.component-management-feedback { color: var(--kf-success); line-height: 1.65; }
@media (max-width: 640px) {
  .component-management-view .page-actions { flex-wrap: wrap; }
  .component-management-view .inline-state { flex-wrap: wrap; gap: .75rem; }
}
</style>
