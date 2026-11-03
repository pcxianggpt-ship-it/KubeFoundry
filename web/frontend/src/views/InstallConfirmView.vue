<template>
  <section class="page-view install-confirm-view">
    <header class="workspace-header">
      <div><RouterLink class="back-link" :to="backRoute"><ArrowLeft />返回安装概览</RouterLink><p class="page-eyebrow">安装确认</p><h1>确认集群安装范围</h1></div>
      <span class="status-label status-label--ready"><CircleCheckFilled />预检查通过</span>
    </header>
    <el-skeleton v-if="loading" :rows="8" animated aria-label="正在加载安装确认信息" />
    <section v-else-if="errorMessage" class="state-panel state-panel--error" role="alert">
      <WarningFilled /><div><h2>确认信息加载失败</h2><p>{{ errorMessage }}</p></div><el-button :icon="Refresh" @click="load">重新加载</el-button>
    </section>
    <template v-else>
      <section class="confirm-summary" aria-label="安装目标摘要">
        <div><span>目标集群</span><strong>{{ cluster.name }}</strong></div>
        <div><span>Kubernetes 版本</span><strong>{{ cluster.k8s_version }}</strong></div>
        <div><span>服务器范围</span><strong>{{ nodes.length }} 个节点</strong></div>
        <div><span>镜像仓库</span><strong>{{ registrySummary }}</strong></div>
      </section>
      <section class="confirm-details">
        <div><h2>网络与介质</h2><dl>
          <dt>Pod 网段</dt><dd>10.244.0.0/16（固定）</dd>
          <dt>Service 网段</dt><dd>10.96.0.0/16（固定）</dd>
          <dt>Kubernetes 工作目录</dt><dd>{{ cluster.kubernetes_work_dir || '-' }}</dd>
          <dt>离线介质目录</dt><dd>{{ settings.paths?.install_media || '-' }}</dd>
        </dl></div>
        <div><h2>节点清单</h2><ul class="confirm-node-list" aria-label="安装目标节点">
          <li v-for="node in nodes" :key="node.id" :class="{ 'is-invalid': !isValidIpv4(node.ip) }" :data-testid="`confirm-node-${node.id}`">
            <strong :title="node.hostname">{{ node.hostname }}</strong>
            <span class="confirm-node-ip"><small>IPv4</small>{{ node.ip || '未配置' }}</span>
            <div class="node-role-cards">
              <NodeRoleBadge
                v-for="role in node.roles || []"
                :key="role"
                :role="role"
                :label="role === 'control_plane' ? '控制节点' : ''"
              />
              <span v-if="!node.roles?.length">-</span>
            </div>
            <el-tag :type="sshStatus(node.node_test_status).tone" size="small">{{ sshStatus(node.node_test_status).label }}</el-tag>
          </li>
        </ul></div>
      </section>
      <el-alert v-if="scopeError" data-testid="install-scope-error" :title="scopeError" type="error" show-icon :closable="false" />
      <section class="confirm-install-plan" data-testid="planned-component-versions">
        <ComponentVersionList :versions="preview.versions || []" />
        <p class="field-hint">版本清单按集群配置展示，实际执行以勾选的安装步骤为准。</p>
      </section>
      <section class="confirm-install-plan" aria-labelledby="install-plan-heading">
        <div class="panel-heading"><div><h2 id="install-plan-heading">安装计划</h2><p>按部署单元组织，共 {{ deploymentUnits.length }} 个单元、{{ plan.length }} 个步骤。</p></div></div>
        <el-checkbox
          data-testid="check-all-install-steps"
          :model-value="selectedSteps.length > 0 && selectedSteps.length === plan.length"
          :indeterminate="selectedSteps.length > 0 && selectedSteps.length < plan.length"
          :disabled="starting || confirmationOpen || !plan.length"
          @change="checked => selectedSteps = checked ? plan.map(step => step.key) : []"
        >全选步骤</el-checkbox>
        <p data-testid="install-step-selection-summary" aria-live="polite">将执行 {{ selectedSteps.length }} 个步骤，跳过 {{ skippedSteps.length }} 个步骤。</p>
        <p class="field-hint">取消勾选可跳过已完成或无需执行的步骤。跳过前请确认后续步骤所需的环境与文件已就绪。</p>
        <DeploymentUnitList v-model:checked-keys="selectedSteps" :units="deploymentUnits" :selectable="false" checkable :disabled="starting || confirmationOpen" aria-label="安装计划部署单元" />
        <el-alert v-if="!selectedSteps.length" title="请至少选择一个安装步骤" type="warning" show-icon :closable="false" />
      </section>
      <el-alert title="安装将修改目标服务器的软件包、网络、容器运行时和 Kubernetes 服务。任务开始后请勿关闭管理服务。" type="warning" show-icon :closable="false" />
      <footer class="confirm-actions">
        <div class="confirm-risk"><el-checkbox data-testid="confirm-install-risk" v-model="riskConfirmed">我已核对目标集群、节点范围和关键配置</el-checkbox><small v-if="!installationScopeValid">节点 IP 修正后才可开始安装</small></div>
        <el-button data-testid="start-install" type="primary" :icon="VideoPlay" :loading="starting" :disabled="!riskConfirmed || !installationScopeValid || !selectedSteps.length || !preview.confirmation_id" @click="showConfirmation">开始安装</el-button>
      </footer>
      <el-dialog v-model="confirmationOpen" title="确认开始安装" width="min(640px, 92vw)" :close-on-click-modal="false" :close-on-press-escape="!starting" :show-close="!starting" :before-close="closeConfirmation" destroy-on-close>
        <p>即将在 <strong>{{ cluster.name }}</strong> 的 {{ nodes.length }} 个节点执行以下安装计划。</p>
        <p>本次执行 {{ selectedSteps.length }} 个步骤，跳过 {{ skippedSteps.length }} 个步骤。</p>
        <div v-if="skippedSteps.length" data-testid="confirm-skipped-steps">
          <h3>本次跳过</h3>
          <ul><li v-for="step in skippedSteps" :key="step.key">{{ step.name }}</li></ul>
        </div>
        <ComponentVersionList :versions="preview.versions || []" title="本次确认版本" />
        <p class="field-hint">确认后开始修改目标服务器；配置或介质发生变化时，需要重新预检查。</p>
        <template #footer>
          <el-button data-testid="cancel-install-confirmation" :disabled="starting" @click="confirmationOpen = false">取消</el-button>
          <el-button data-testid="submit-install-confirmation" type="primary" :loading="starting" @click="start">确认并开始安装</el-button>
        </template>
      </el-dialog>
    </template>
  </section>
</template>

<script setup>
import { computed, onMounted, ref, watch } from 'vue';
import { ArrowLeft, CircleCheckFilled, Refresh, VideoPlay, WarningFilled } from '@element-plus/icons-vue';
import { RouterLink, useRoute, useRouter } from 'vue-router';
import DeploymentUnitList from '../components/jobs/DeploymentUnitList.vue';
import ComponentVersionList from '../components/jobs/ComponentVersionList.vue';
import NodeRoleBadge from '../components/nodes/NodeRoleBadge.vue';
import { groupDeploymentUnits } from '../components/jobs/deploymentUnits';
import { getCluster, getClusterSettings, getInstallPlan, getInstallPreview, listJobs, listNodes, startInstall } from '../api/client';
import { safeErrorMessage } from '../utils/redaction';

const route = useRoute();
const router = useRouter();
const clusterId = String(route.params.clusterId);
const cluster = ref({});
const nodes = ref([]);
const plan = ref([]);
const selectedSteps = ref([]);
const settings = ref({ paths: {}, env: {}, advanced: {} });
const loading = ref(true);
const starting = ref(false);
const riskConfirmed = ref(false);
const confirmationOpen = ref(false);
const preview = ref({});
const errorMessage = ref('');
const backRoute = computed(() => ({ name: 'install-overview', params: { clusterId } }));
const deploymentUnits = computed(() => groupDeploymentUnits(plan.value));
const skippedSteps = computed(() => plan.value.filter(step => !selectedSteps.value.includes(step.key)));
watch(selectedSteps, () => { riskConfirmed.value = false; });
const invalidNodes = computed(() => nodes.value.filter((node) => !isValidIpv4(node.ip)));
const installationScopeValid = computed(() => nodes.value.length > 0 && invalidNodes.value.length === 0);
const scopeError = computed(() => {
  if (!nodes.value.length) return '安装范围中没有节点，无法开始安装。';
  if (!invalidNodes.value.length) return '';
  return `以下节点缺少合法 IPv4 地址：${invalidNodes.value.map((node) => node.hostname || `节点 #${node.id}`).join('、')}`;
});
const registrySummary = computed(() => {
  const registry = nodes.value.find((node) => node.roles?.includes('registry'));
  if (!registry) return '未找到 Registry 节点';
  return `${registry.hostname} (${registry.ip ? `${registry.ip}:5000` : '未配置 IP'})`;
});

onMounted(load);
function items(payload) { return Array.isArray(payload) ? payload : payload?.items || []; }
async function load() {
  loading.value = true; errorMessage.value = ''; riskConfirmed.value = false; preview.value = {};
  try {
    const [clusterPayload, nodePayload, settingPayload, jobPayload, planPayload] = await Promise.all([
      getCluster(clusterId), listNodes(clusterId), getClusterSettings(clusterId), listJobs(clusterId),
      getInstallPlan(clusterId)
    ]);
    cluster.value = clusterPayload?.data || clusterPayload;
    nodes.value = items(nodePayload);
    settings.value = settingPayload || settings.value;
    plan.value = items(planPayload);
    selectedSteps.value = plan.value.map(step => step.key);
    const passed = items(jobPayload).some((job) => job.job_type === 'precheck' && job.status === 'success');
    if (!passed) throw new Error('未找到成功的部署预检查，请返回预检查阶段重新执行。');
    preview.value = await getInstallPreview(clusterId);
  } catch (error) { errorMessage.value = safeErrorMessage(error, '安装确认信息加载失败，请重试。'); }
  finally { loading.value = false; }
}
function showConfirmation() {
  if (riskConfirmed.value && installationScopeValid.value && selectedSteps.value.length && preview.value.confirmation_id && !starting.value) confirmationOpen.value = true;
}
function closeConfirmation(done) { if (!starting.value) done(); }
async function start() {
  if (!confirmationOpen.value || !riskConfirmed.value || !installationScopeValid.value || !selectedSteps.value.length || !preview.value.confirmation_id || starting.value) return;
  starting.value = true; errorMessage.value = '';
  try {
    const accepted = await startInstall(clusterId, preview.value.confirmation_id, selectedSteps.value);
    await router.push({ name: 'cluster-job-execution', params: { clusterId, jobId: String(accepted.job_id || accepted.id) } });
  } catch (error) {
    confirmationOpen.value = false;
    errorMessage.value = safeErrorMessage(error, '安装任务启动失败，请检查预检查状态。');
  }
  finally { starting.value = false; }
}
function isValidIpv4(value) {
  if (typeof value !== 'string' || !value.trim()) return false;
  const octets = value.trim().split('.');
  return octets.length === 4 && octets.every((octet) => /^\d{1,3}$/.test(octet) && Number(octet) <= 255);
}
function sshStatus(status) {
  return status === 'success'
    ? { label: '免密已验证', tone: 'success' }
    : { label: '免密未验证', tone: 'danger' };
}
</script>
