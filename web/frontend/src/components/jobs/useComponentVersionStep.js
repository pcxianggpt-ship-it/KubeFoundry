import { computed, onBeforeUnmount, ref, watch } from 'vue';
import { getJobComponentVersions } from '../../api/client';
import { safeErrorMessage } from '../../utils/redaction';
import { isTerminalJob } from './jobStatus';

export const COMPONENT_VERSION_STEP_ID = 'component-version-verification';

// 版本报告是安装收尾时保存的只读结果，不参与部署任务的进度和重试。
export function useComponentVersionStep(job, steps) {
  const report = ref(emptyReport());
  const loading = ref(false);
  const error = ref('');
  let sequence = 0;

  watch([() => job.value.id, () => job.value.job_type, () => isTerminalJob(job.value.status)], () => {
    sequence++;
    report.value = emptyReport();
    loading.value = false;
    error.value = '';
    if (job.value.id && job.value.job_type === 'install' && isTerminalJob(job.value.status)) refresh();
  }, { immediate: true });
  onBeforeUnmount(() => { sequence++; });

  async function refresh() {
    if (!job.value.id || job.value.job_type !== 'install' || !isTerminalJob(job.value.status)) return;
    const request = ++sequence;
    loading.value = true;
    error.value = '';
    try {
      const data = await getJobComponentVersions(job.value.id);
      if (request === sequence) report.value = data;
    } catch (failure) {
      if (request === sequence) error.value = safeErrorMessage(failure, '组件版本报告加载失败');
    } finally {
      if (request === sequence) loading.value = false;
    }
  }

  const unit = computed(() => {
    if (job.value.job_type !== 'install') return null;
    const terminal = isTerminalJob(job.value.status);
    let status = 'pending';
    let label = '等待安装完成';
    if (!terminal && job.value.status === 'running' && steps.value.length
        && steps.value.every(step => ['success', 'skipped'].includes(step.status))) {
      status = 'running'; label = '正在检测';
    } else if (loading.value) {
      status = 'running'; label = '正在读取';
    } else if (terminal && error.value) {
      label = '读取失败';
    } else if (terminal && !report.value.available) {
      status = 'skipped'; label = '未采集';
    } else if (terminal && !report.value.items?.length) {
      status = 'skipped'; label = '未验证';
    } else if (terminal) {
      const matched = report.value.items.every(row => row.status === 'matched');
      status = matched ? 'success' : 'pending';
      label = matched ? '全部一致' : '待核查';
    }
    return {
      key: COMPONENT_VERSION_STEP_ID,
      name: '组件版本验证',
      steps: [{ id: COMPONENT_VERSION_STEP_ID, name: '组件版本验证', status, status_label: label, nodes: [] }],
      summary: {
        status, label,
        description: terminal ? (report.value.available ? `${report.value.items?.length || 0} 项检测结果` : '检测报告') : '安装结束后检测'
      }
    };
  });

  return { report, loading, error, refresh, unit };
}

function emptyReport() {
  return { available: false, items: [], message: '安装结束后自动检测组件版本。' };
}
