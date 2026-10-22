<template>
  <section class="page-view cluster-recovery-view">
    <header class="page-header">
      <div>
        <RouterLink class="back-link" :to="{ name: 'cluster-recovery-list' }"><ArrowLeft aria-hidden="true" />返回集群列表</RouterLink>
        <p class="page-eyebrow">集群恢复及重置</p>
        <h1>{{ cluster?.name || '集群维护' }}</h1>
        <p>核对目标节点、查看维护记录并执行远程重置。</p>
      </div>
      <div class="page-actions"><el-button :icon="Refresh" :loading="loading" @click="load">刷新</el-button></div>
    </header>

    <el-skeleton v-if="loading" :rows="6" animated aria-label="正在加载集群维护状态" />
    <section v-else-if="errorMessage" class="state-panel state-panel--error" role="alert">
      <WarningFilled aria-hidden="true" />
      <div><h2>维护状态加载失败</h2><p>{{ errorMessage }}</p></div>
      <el-button :icon="Refresh" @click="load">重新加载</el-button>
    </section>
    <template v-else-if="cluster">
      <section class="install-overview-summary" aria-label="集群维护状态">
        <div><span>Kubernetes</span><strong>{{ cluster.k8s_version || '-' }}</strong></div>
        <div><span>目标节点</span><strong>{{ nodes.length }} 台</strong></div>
        <div><span>最近重置</span><strong>{{ latestReset ? jobStatusLabel(latestReset.status) : '暂无记录' }}</strong></div>
      </section>

      <section v-if="activeJob" class="inline-state" role="status">
        <Clock aria-hidden="true" />
        <div><strong>集群有任务正在执行</strong><p>当前任务结束后可发起重置。</p></div>
        <RouterLink class="el-button" :to="jobRoute(activeJob)">查看任务</RouterLink>
      </section>

      <section class="install-overview-actions" aria-label="集群维护操作">
        <div>
          <h2>重置集群</h2>
          <p>清理受管 Kubernetes 数据、网络配置和默认命名空间中的全部容器，保留集群配置与任务记录。</p>
          <p v-if="!cluster.configuration_locked">当前集群尚无可重置的安装记录。</p>
          <el-button data-testid="reset-cluster" type="danger" plain :disabled="!resetAvailable" @click="goToReset">核对重置范围</el-button>
        </div>
      </section>

      <EtcdRestorePanel :key="cluster.id" :cluster="cluster" :busy="Boolean(activeJob)" @import-busy="importing = $event" />

      <section class="install-history" aria-labelledby="recovery-nodes-title">
        <div class="panel-heading"><h2 id="recovery-nodes-title">目标节点</h2><span>{{ nodes.length }} 台</span></div>
        <div v-if="nodes.length" class="cluster-table-wrap">
          <table class="cluster-table">
            <thead><tr><th scope="col">节点</th><th scope="col">IP 地址</th><th scope="col">角色</th></tr></thead>
            <tbody><tr v-for="node in nodes" :key="node.id"><td>{{ node.hostname }}</td><td>{{ node.ip }}</td><td><NodeRoleBadge v-for="role in node.roles || []" :key="role" :role="role" /></td></tr></tbody>
          </table>
        </div>
        <p v-else class="empty-copy">暂无目标节点</p>
      </section>

      <section class="install-history" aria-labelledby="recovery-history-title">
        <div class="panel-heading"><h2 id="recovery-history-title">维护任务记录</h2><span>{{ maintenanceJobs.length }} 项</span></div>
        <div v-if="maintenanceJobs.length" class="cluster-table-wrap">
          <table class="cluster-table">
            <thead><tr><th scope="col">任务</th><th scope="col">类型</th><th scope="col">状态</th><th scope="col">创建时间</th><th scope="col"><span class="visually-hidden">操作</span></th></tr></thead>
            <tbody><tr v-for="item in maintenanceJobs" :key="item.id"><td>#{{ item.id }}</td><td>{{ { restore: '恢复', reset: '重置', etcd_import: '快照导入' }[item.job_type] }}</td><td>{{ jobStatusLabel(item.status) }}</td><td>{{ formatTime(item.created_at) }}</td><td><RouterLink class="cluster-row__action" :to="jobRoute(item)">查看进度</RouterLink></td></tr></tbody>
          </table>
        </div>
        <p v-else class="empty-copy">暂无维护任务记录</p>
      </section>
    </template>
  </section>
</template>

<script setup>
import { computed, onMounted, ref, watch } from 'vue';
import { RouterLink, useRoute, useRouter } from 'vue-router';
import { ArrowLeft, Clock, Refresh, WarningFilled } from '@element-plus/icons-vue';
import NodeRoleBadge from '../components/nodes/NodeRoleBadge.vue';
import EtcdRestorePanel from '../components/deployment/EtcdRestorePanel.vue';
import { jobStatusLabel } from '../components/jobs/jobStatus';
import { getCluster, listJobs, listNodes } from '../api/client';
import { safeErrorMessage } from '../utils/redaction';

const route = useRoute();
const router = useRouter();
const clusterId = computed(() => String(route.params.clusterId));
const cluster = ref(null);
const jobs = ref([]);
const nodes = ref([]);
const loading = ref(true);
const importing = ref(false);
const errorMessage = ref('');
let loadSequence = 0;
const maintenanceJobs = computed(() => jobs.value.filter((job) => ['reset', 'restore', 'etcd_import'].includes(job.job_type)).slice().sort((a, b) => Number(b.id) - Number(a.id)));
const latestReset = computed(() => maintenanceJobs.value.find(job => job.job_type === 'reset'));
const activeJob = computed(() => jobs.value.find((job) => ['precheck', 'install', 'component_install', 'component_uninstall', 'component_reinstall', 'component_deploy', 'reset', 'restore', 'etcd_import', 'node_test'].includes(job.job_type)
  && ['pending', 'running'].includes(job.status)));
const resetAvailable = computed(() => Boolean(cluster.value?.configuration_locked) && nodes.value.length > 0 && !activeJob.value && !importing.value);

onMounted(load);
watch(clusterId, load);
function items(payload) { return Array.isArray(payload) ? payload : payload?.items || []; }
function jobRoute(job) {
  return { name: ['reset', 'restore', 'etcd_import'].includes(job.job_type) ? 'recovery-job-execution' : 'cluster-job-execution', params: { clusterId: clusterId.value, jobId: String(job.id) } };
}
function goToReset() { if (resetAvailable.value) router.push({ name: 'reset-confirm', params: { clusterId: clusterId.value } }); }
function formatTime(value) {
  const date = new Date(value);
  return !value || Number.isNaN(date.getTime()) ? '-' : date.toLocaleString('zh-CN', { hour12: false });
}
async function load() {
  const sequence = ++loadSequence;
  const requestedId = clusterId.value;
  loading.value = true;
  errorMessage.value = '';
  try {
    const [clusterPayload, nodePayload, jobPayload] = await Promise.all([getCluster(requestedId), listNodes(requestedId), listJobs(requestedId)]);
    if (sequence !== loadSequence) return;
    cluster.value = clusterPayload?.data || clusterPayload;
    nodes.value = items(nodePayload).filter((node) => !node.is_draft);
    jobs.value = items(jobPayload);
  } catch (error) {
    if (sequence === loadSequence) errorMessage.value = safeErrorMessage(error, '无法加载集群维护状态。');
  } finally {
    if (sequence === loadSequence) loading.value = false;
  }
}
</script>

<style scoped>
.cluster-recovery-view .install-overview-actions {
  grid-template-columns: minmax(0, 1fr);
  margin-bottom: 32px;
}
.cluster-recovery-view .install-overview-actions > div:first-child {
  border-color: var(--kf-divider);
}
.cluster-recovery-view .install-history + .install-history {
  margin-top: 32px;
}
</style>
