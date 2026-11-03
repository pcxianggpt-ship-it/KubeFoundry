<template>
  <section class="precheck-view">
    <div class="section-heading">
      <div><p class="section-kicker">04 / 部署预检查</p><h2>部署预检查</h2></div>
      <el-button
        data-testid="start-precheck"
        type="primary"
        :icon="CircleCheck"
        :loading="running"
        :disabled="loading || running"
        @click="runPrecheck"
      >预检查</el-button>
    </div>

    <el-skeleton v-if="loading" :rows="5" animated aria-label="正在加载预检查状态" />
    <section v-else-if="errorMessage" class="inline-error" role="alert">
      <span>{{ errorMessage }}</span><el-button :icon="Refresh" @click="loadLatest">重试</el-button>
    </section>
    <template v-else>
      <el-alert
        v-if="running"
        title="正在检查所有节点，完成后请核对检查结果与警告风险"
        type="info"
        show-icon
        :closable="false"
      />
      <el-alert
        v-else-if="jobFailed"
        title="预检查任务未完成，请查看失败项或重新执行"
        type="error"
        show-icon
        :closable="false"
      />
      <el-alert
        v-else-if="failedResults.length"
        title="预检查未通过，请处理失败项后重新检查"
        type="error"
        show-icon
        :closable="false"
      />
      <section v-if="warningResults.length" class="precheck-warnings" data-testid="precheck-warnings" aria-labelledby="precheck-warning-title">
        <el-alert
          id="precheck-warning-title"
          :title="`发现 ${warningResults.length} 项警告，请逐项核对风险`"
          description="请核对下方警告及风险说明，确认后再继续安装。"
          type="warning"
          show-icon
          :closable="false"
        />
      </section>
      <section v-if="results.length">
        <div class="precheck-results-heading">
          <span role="status">警告及异常 {{ abnormalResults.length }} 项，正常 {{ normalResults.length }} 项</span>
          <el-button
            v-if="normalResults.length"
            data-testid="toggle-normal-precheck-results"
            :icon="normalExpanded ? ArrowUp : ArrowDown"
            :aria-expanded="normalExpanded"
            aria-controls="precheck-result-details"
            @click="normalExpanded = !normalExpanded"
          >{{ normalExpanded ? '收起正常项' : '查看所有' }}（{{ normalExpanded ? normalResults.length : results.length }}）</el-button>
        </div>
        <div id="precheck-result-details">
          <div v-if="visibleResults.length" class="precheck-table-wrap">
            <table class="precheck-table" data-testid="precheck-results">
              <thead><tr><th>节点</th><th>检查项</th><th>级别</th><th>状态</th><th>结果</th></tr></thead>
              <tbody><tr v-for="item in visibleResults" :key="item.id">
                <td><strong>{{ item.hostname }}</strong><small>{{ item.ip || '' }}</small></td>
                <td>{{ item.check_name }}</td>
                <td>{{ severityLabel(item.severity) }}</td>
                <td><el-tag :type="resultTone(item.status)" size="small">{{ resultLabel(item.status) }}</el-tag></td>
                <td>
                  <p class="precheck-result-message">{{ item.message || item.detail || '-' }}</p>
                  <small v-if="item.message && item.detail && item.detail !== item.message" class="precheck-result-detail">{{ item.detail }}</small>
                </td>
              </tr></tbody>
            </table>
          </div>
          <p v-else class="field-hint" role="status">当前已返回的检查项均正常，可展开查看。</p>
        </div>
      </section>
      <div v-else class="inline-state" role="status">
        <CircleCheck aria-hidden="true" />
        <div><strong>准备执行部署预检查</strong><p>检查节点连通性、系统环境、安装介质和关键配置。</p></div>
      </div>
      <div v-if="jobSucceeded" class="precheck-actions">
        <el-button data-testid="confirm-precheck" type="primary" :disabled="!canContinue" @click="continueToInstall">
          {{ warningResults.length ? '我已了解风险，继续安装' : '进入安装确认' }}
        </el-button>
      </div>
    </template>
  </section>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { ArrowDown, ArrowUp, CircleCheck, Refresh } from '@element-plus/icons-vue';
import { useRouter } from 'vue-router';
import { getPrecheckResults, listJobs, startPrecheck } from '../api/client';
import { isTerminalJob } from '../components/jobs/jobStatus';
import { safeErrorMessage } from '../utils/redaction';

const props = defineProps({ clusterId: { type: [String, Number], required: true } });
const router = useRouter();
const loading = ref(true);
const running = ref(false);
const jobFailed = ref(false);
const jobSucceeded = ref(false);
const errorMessage = ref('');
const results = ref([]);
const normalExpanded = ref(false);
let eventSource;
let requestVersion = 0;
let resultsRequest = 0;

const warningResults = computed(() => results.value.filter((item) => item.status === 'warning'
  || (item.severity === 'warning' && item.status === 'fail')));
const normalResults = computed(() => results.value.filter((item) => ['pass', 'success'].includes(item.status)));
const abnormalResults = computed(() => results.value.filter((item) => !['pass', 'success'].includes(item.status)));
const failedResults = computed(() => abnormalResults.value.filter(item => !warningResults.value.includes(item)));
const visibleResults = computed(() => normalExpanded.value
  ? [...abnormalResults.value, ...normalResults.value] : abnormalResults.value);
const canContinue = computed(() => jobSucceeded.value && !loading.value && !running.value
  && !errorMessage.value && results.value.length > 0 && !failedResults.value.length);

onMounted(loadLatest);
onBeforeUnmount(() => { requestVersion++; disconnect(); });
watch(() => props.clusterId, loadLatest);

function items(payload) { return Array.isArray(payload) ? payload : payload?.items || []; }

async function loadLatest() {
  const version = ++requestVersion;
  disconnect();
  loading.value = true;
  running.value = false;
  errorMessage.value = '';
  jobFailed.value = false;
  jobSucceeded.value = false;
  results.value = [];
  normalExpanded.value = false;
  try {
    const jobs = items(await listJobs(props.clusterId));
    if (version !== requestVersion) return;
    const latest = jobs.filter((job) => job.job_type === 'precheck').sort((a, b) => b.id - a.id)[0];
    if (!latest) { results.value = []; return; }
    const latestResults = items(await getPrecheckResults(latest.id));
    if (version !== requestVersion) return;
    results.value = latestResults;
    if (!isTerminalJob(latest.status)) {
      running.value = true;
      connect(latest.id, version);
    } else {
      running.value = false;
      jobFailed.value = latest.status !== 'success';
      jobSucceeded.value = latest.status === 'success';
    }
  } catch (error) {
    if (version !== requestVersion) return;
    errorMessage.value = safeErrorMessage(error, '预检查状态加载失败，请重试。');
  } finally {
    if (version === requestVersion) loading.value = false;
  }
}

async function runPrecheck() {
  if (loading.value || running.value) return;
  const version = ++requestVersion;
  disconnect();
  running.value = true;
  jobFailed.value = false;
  jobSucceeded.value = false;
  results.value = [];
  normalExpanded.value = false;
  errorMessage.value = '';
  try {
    const accepted = await startPrecheck(props.clusterId);
    if (version !== requestVersion) return;
    connect(accepted.job_id || accepted.id, version);
  } catch (error) {
    if (version !== requestVersion) return;
    running.value = false;
    errorMessage.value = safeErrorMessage(error, '预检查启动失败，请重试。');
  }
}

function connect(jobId, version) {
  disconnect();
  eventSource = new EventSource(`/api/jobs/${jobId}/events`);
  eventSource.addEventListener('precheck.result', () => refreshResults(jobId, version));
  eventSource.addEventListener('job.status', event => handleJobStatus(event, jobId, version));
  eventSource.onerror = () => {
    if (version === requestVersion) errorMessage.value = '实时连接已中断，刷新页面可恢复任务状态。';
  };
}

async function refreshResults(jobId, version) {
  if (version !== requestVersion || !running.value) return;
  const request = ++resultsRequest;
  try {
    const payload = await getPrecheckResults(jobId);
    if (version === requestVersion && request === resultsRequest) results.value = items(payload);
  } catch (error) { /* 终态时再次读取 */ }
}

async function handleJobStatus(event, jobId, version) {
  if (version !== requestVersion) return;
  const payload = parseEvent(event);
  if (!isTerminalJob(payload.status)) return;
  disconnect();
  resultsRequest++;
  try {
    const finalResults = items(await getPrecheckResults(jobId));
    if (version !== requestVersion) return;
    if (!finalResults.length) throw new Error('预检查未返回检查结果，请重新执行预检查。');
    resultsRequest++;
    results.value = finalResults;
    running.value = false;
    jobFailed.value = payload.status !== 'success';
    jobSucceeded.value = payload.status === 'success';
    errorMessage.value = '';
    if (canContinue.value && !abnormalResults.value.length) await continueToInstall();
  } catch (error) {
    if (version !== requestVersion) return;
    running.value = false;
    errorMessage.value = safeErrorMessage(error, '预检查结果加载失败，请重试后核对警告风险。');
  }
}

async function continueToInstall() {
  if (!canContinue.value) return;
  await router.push({ name: 'install-confirm', params: { clusterId: String(props.clusterId) } });
}

function parseEvent(event) {
  try { const parsed = JSON.parse(event.data); return parsed.payload || parsed; } catch (error) { return {}; }
}

function disconnect() { eventSource?.close(); eventSource = null; }
function resultLabel(status) { return { pass: '通过', fail: '失败', failed: '失败', error: '异常', warning: '警告', success: '通过', pending: '待检查' }[status] || '异常'; }
function resultTone(status) { return ['pass', 'success'].includes(status) ? 'success' : status === 'warning' ? 'warning' : 'danger'; }
function severityLabel(severity) { return severity === 'error' ? '阻断' : severity === 'warning' ? '警告' : '提示'; }
</script>

<style scoped>
.precheck-warnings { margin-top: 18px; }
.precheck-results-heading { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 12px; margin-top: 18px; }
.precheck-result-message { margin: 0; }
.precheck-result-detail { display: block; margin-top: 6px; color: var(--kf-muted); white-space: pre-wrap; overflow-wrap: anywhere; }
.precheck-actions { display: flex; justify-content: flex-end; margin-top: 20px; }
</style>
