<template>
  <section class="page-view install-overview-view">
    <header class="page-header">
      <div>
        <p class="page-eyebrow">集群安装</p>
        <h1>{{ cluster?.name || '集群安装' }}</h1>
        <p>从预检查开始，确认安装范围并跟踪远程任务。</p>
      </div>
      <div class="page-actions">
        <el-button :icon="Refresh" :loading="loading" @click="load">刷新</el-button>
        <RouterLink class="el-button" :to="configRoute">查看配置</RouterLink>
        <RouterLink class="el-button" data-testid="manage-components-from-overview" :to="componentsRoute">管理组件</RouterLink>
        <RouterLink class="el-button" data-testid="cluster-recovery-from-overview" :to="recoveryRoute">恢复及重置</RouterLink>
      </div>
    </header>

    <el-skeleton v-if="loading" :rows="6" animated aria-label="正在加载集群安装状态" />
    <section v-else-if="errorMessage" class="state-panel state-panel--error" role="alert">
      <WarningFilled aria-hidden="true" />
      <div><h2>安装状态加载失败</h2><p>{{ errorMessage }}</p></div>
      <el-button :icon="Refresh" @click="load">重新加载</el-button>
    </section>
    <template v-else-if="cluster">
      <section class="install-overview-summary" aria-label="集群安装状态">
        <div><span>配置状态</span><strong>{{ configurationLabel }}</strong></div>
        <div><span>最近预检查</span><strong>{{ jobLabel(latestPrecheck) }}</strong></div>
        <div><span>最近安装</span><strong>{{ jobLabel(latestInstall) }}</strong></div>
        <div><span>最近组件补装</span><strong>{{ jobLabel(latestComponentInstall) }}</strong></div>
      </section>

      <section class="install-overview-actions" aria-label="安装操作">
        <div>
          <h2>开始安装</h2>
          <p>先执行部署预检查；全部通过后进入安装确认并创建安装任务。</p>
          <el-button data-testid="start-install-from-overview" type="primary" :disabled="!installAvailable" @click="goToPrecheck">开始安装</el-button>
        </div>
        <div v-if="cluster.configuration_locked">
          <h2>组件补装</h2>
          <p>仅执行当前启用且尚未安装或安装失败的 Kubemate 组件组。</p>
          <el-button data-testid="start-component-install" type="primary" plain :disabled="Boolean(activeJob)" @click="startComponents">安装待安装组件</el-button>
        </div>
      </section>

      <section v-if="activeJob" class="inline-state" role="status">
        <Clock aria-hidden="true" />
        <div><strong>{{ jobTypeLabel(activeJob.job_type) }}正在执行</strong><p>页面刷新后可继续查看任务进度和日志。</p></div>
        <RouterLink class="el-button" :to="jobRoute(activeJob)">查看任务</RouterLink>
      </section>

      <section class="install-history" aria-labelledby="install-history-title">
        <div class="panel-heading">
          <h2 id="install-history-title">安装任务记录</h2>
          <span>{{ installJobs.length }} 项</span>
        </div>
        <div v-if="installJobs.length" class="cluster-table-wrap">
          <table class="cluster-table">
            <thead><tr><th scope="col">任务 ID</th><th scope="col">类型</th><th scope="col">运行方式</th><th scope="col">状态</th><th scope="col">创建时间</th><th scope="col">开始时间</th><th scope="col">结束时间</th><th scope="col"><span class="visually-hidden">操作</span></th></tr></thead>
            <tbody>
              <tr v-for="item in installJobs" :key="item.id" data-testid="install-history-row">
                <td>#{{ item.id }}</td><td>{{ jobTypeLabel(item.job_type) }}</td><td>{{ runModeLabel(item) }}</td><td>{{ statusLabel(item.status) }}</td>
                <td>{{ formatTime(item.created_at) }}</td><td>{{ formatTime(item.started_at) }}</td><td>{{ formatTime(item.finished_at) }}</td>
                <td><RouterLink class="cluster-row__action" :to="jobRoute(item)">查看进度</RouterLink></td>
              </tr>
            </tbody>
          </table>
        </div>
        <p v-else class="empty-copy">暂无安装任务记录</p>
      </section>
    </template>
  </section>
</template>

<script setup>
import { computed, onMounted, ref, watch } from 'vue';
import { Clock, Refresh, WarningFilled } from '@element-plus/icons-vue';
import { RouterLink, useRoute, useRouter } from 'vue-router';
import { getCluster, listJobs, startComponentInstall } from '../api/client';
import { safeErrorMessage } from '../utils/redaction';

const route = useRoute();
const router = useRouter();
const cluster = ref(null);
const jobs = ref([]);
const loading = ref(true);
const errorMessage = ref('');
const clusterId = computed(() => String(route.params.clusterId));
const latestPrecheck = computed(() => latest('precheck'));
const latestInstall = computed(() => latest('install'));
const latestComponentInstall = computed(() => latest('component_install'));
const activeJob = computed(() => jobs.value.find((job) => ['precheck', 'install', 'component_install', 'component_uninstall', 'component_reinstall', 'reset', 'restore', 'etcd_import', 'node_test'].includes(job.job_type)
  && ['pending', 'running'].includes(job.status)) || null);
const installJobs = computed(() => jobs.value
  .filter((job) => ['install', 'component_install'].includes(job.job_type))
  .slice().sort((a, b) => Number(b.id) - Number(a.id)));
const installAvailable = computed(() => !activeJob.value && !cluster.value?.configuration_locked);
const configurationLabel = computed(() => cluster.value?.configuration_locked ? '安装成功后已锁定' : '可编辑');
const configRoute = computed(() => ({ name: 'cluster-config-workspace', params: { clusterId: clusterId.value, stage: 'cluster-info' } }));
const precheckRoute = computed(() => ({ name: 'install-precheck', params: { clusterId: clusterId.value } }));
const recoveryRoute = computed(() => ({ name: 'recovery-overview', params: { clusterId: clusterId.value } }));
const componentsRoute = computed(() => ({ name: 'component-management', params: { clusterId: clusterId.value } }));

onMounted(load);
watch(clusterId, load);

function items(payload) { return Array.isArray(payload) ? payload : payload?.items || []; }
function latest(type) { return jobs.value.filter((job) => job.job_type === type).sort((a, b) => b.id - a.id)[0] || null; }
function jobLabel(job) { return job ? `${jobTypeLabel(job.job_type)}${statusLabel(job.status)}` : '暂无任务'; }
function jobTypeLabel(type) { return { precheck: '预检查', install: '安装', component_install: '组件加装', component_uninstall: '组件卸载', component_reinstall: '组件重装', reset: '重置', restore: '恢复', etcd_import: '快照导入', node_test: '节点测试' }[type] || '任务'; }
function statusLabel(status) { return { pending: '等待中', running: '执行中', success: '成功', partial_success: '部分成功', failed: '失败', interrupted: '已中断' }[status] || '未完成'; }
function runModeLabel(job) {
  if (job.run_mode === 'resume') return `断点续跑自 #${job.source_job_id}`;
  if (job.run_mode === 'rerun') return `全量重跑自 #${job.source_job_id}`;
  return '正常执行';
}
function jobRoute(job) { return { name: ['reset', 'restore', 'etcd_import'].includes(job.job_type) ? 'recovery-job-execution' : 'cluster-job-execution', params: { clusterId: clusterId.value, jobId: String(job.id) } }; }
function formatTime(value) { return value ? new Intl.DateTimeFormat('zh-CN', { dateStyle: 'short', timeStyle: 'medium', hour12: false }).format(new Date(value)) : '-'; }
function goToPrecheck() { if (installAvailable.value) router.push(precheckRoute.value); }
async function startComponents() {
  if (activeJob.value) return;
  try {
    const accepted = await startComponentInstall(clusterId.value);
    await router.push({ name: 'cluster-job-execution', params: { clusterId: clusterId.value, jobId: String(accepted.job_id || accepted.id) } });
  } catch (error) {
    errorMessage.value = safeErrorMessage(error, '组件补装任务启动失败，请检查组件预检查状态。');
  }
}

async function load() {
  loading.value = true;
  errorMessage.value = '';
  try {
    const [clusterPayload, jobsPayload] = await Promise.all([getCluster(clusterId.value), listJobs(clusterId.value)]);
    cluster.value = clusterPayload?.data || clusterPayload;
    jobs.value = items(jobsPayload);
  } catch (error) {
    errorMessage.value = safeErrorMessage(error, '无法加载集群安装状态。');
  } finally {
    loading.value = false;
  }
}
</script>
