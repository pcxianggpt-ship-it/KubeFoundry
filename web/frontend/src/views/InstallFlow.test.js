import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { createMemoryHistory } from 'vue-router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import PrecheckView from './PrecheckView.vue';
import InstallConfirmView from './InstallConfirmView.vue';
import InstallOverviewView from './InstallOverviewView.vue';
import JobExecutionView from './JobExecutionView.vue';
import { createAppRouter } from '../router';
import {
  getCluster,
  getClusterSettings,
  getClusterJob,
  getJob,
  getJobComponentVersions,
  getJobLogs,
  getJobSteps,
  getInstallPlan,
  getInstallPreview,
  getPrecheckResults,
  listJobs,
  listNodes,
  resumeInstallJob,
  rerunInstallJob,
  startComponentInstall,
  startInstall,
  startPrecheck
} from '../api/client';

vi.mock('../api/client', () => ({
  getCluster: vi.fn(),
  getClusterSettings: vi.fn(),
  getClusterJob: vi.fn(),
  getJob: vi.fn(),
  getJobComponentVersions: vi.fn(),
  getJobLogs: vi.fn(),
  getJobSteps: vi.fn(),
  getInstallPlan: vi.fn(),
  getInstallPreview: vi.fn(),
  getPrecheckResults: vi.fn(),
  listJobs: vi.fn(),
  listNodes: vi.fn(),
  resumeInstallJob: vi.fn(),
  rerunInstallJob: vi.fn(),
  startComponentInstall: vi.fn(),
  startInstall: vi.fn(),
  startPrecheck: vi.fn()
}));
enableAutoUnmount(afterEach);
afterEach(() => vi.unstubAllGlobals());

class FakeEventSource {
  static instances = [];
  constructor(url) {
    this.url = url;
    this.listeners = new Map();
    FakeEventSource.instances.push(this);
  }
  addEventListener(name, listener) { this.listeners.set(name, listener); }
  emit(name, payload) { this.listeners.get(name)?.({ data: JSON.stringify(payload) }); }
  close() { this.closed = true; }
}

async function mountAt(component, path, props = {}) {
  const router = createAppRouter(createMemoryHistory());
  await router.push(path);
  await router.isReady();
  const wrapper = mount(component, {
    attachTo: document.body,
    props,
    global: { plugins: [ElementPlus, router] }
  });
  await flushPromises();
  return { router, wrapper };
}

describe('安装流程', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    FakeEventSource.instances = [];
    vi.stubGlobal('EventSource', FakeEventSource);
    listJobs.mockResolvedValue({ items: [] });
    getPrecheckResults.mockResolvedValue({ items: [
      { id: 1, hostname: 'cp-1', check_name: '操作系统', severity: 'warning', status: 'pass', message: '麒麟系统' }
    ] });
    getClusterJob.mockImplementation((_clusterId, jobId) => getJob(jobId));
    getInstallPlan.mockResolvedValue({ items: [] });
    getJobComponentVersions.mockResolvedValue({ available: false, items: [], message: '该历史任务未采集组件版本' });
    getInstallPreview.mockResolvedValue({ confirmation_id: '0a58d402-2c2c-4dfb-9eb8-0f62d0242401', versions: [
      { key: 'kubernetes', name: 'Kubernetes', version: '1.30.14', kind: 'binary', source: '安装配置' },
      { key: 'containerd', name: 'containerd', version: '1.7.18', kind: 'binary', source: '离线介质' },
      { key: 'kubemate', name: 'kubemate', version: '1.30.2.7', kind: 'image', reference: 'registry:5000/amarsoft/kubemate:1.30.2.7' },
      { key: 'kubemate:duplicate', name: 'Kubemate', version: 'v1.30.2.7', kind: 'image', reference: 'other-registry/amarsoft/kubemate:v1.30.2.7' }
    ] });
  });

  it('预检查全部成功后进入安装确认，但不自动开始安装', async () => {
    startPrecheck.mockResolvedValue({ job_id: 81, status: 'pending' });
    const { router, wrapper } = await mountAt(PrecheckView, '/cluster-install/42/precheck', { clusterId: 42 });

    await wrapper.get('[data-testid="start-precheck"]').trigger('click');
    await flushPromises();
    expect(FakeEventSource.instances[0].url).toBe('/api/jobs/81/events');

    FakeEventSource.instances[0].emit('job.status', { payload: { status: 'success' } });
    await flushPromises();

    expect(getPrecheckResults).toHaveBeenCalledWith(81);
    expect(router.currentRoute.value.fullPath).toBe('/cluster-install/42/confirm');
    expect(startInstall).not.toHaveBeenCalled();
  });

  it('预检查汇总全部实际警告及风险说明，确认后才进入安装页', async () => {
    startPrecheck.mockResolvedValue({ job_id: 81, status: 'pending' });
    getPrecheckResults.mockResolvedValue({ items: [
      { id: 1, hostname: 'cp-1', ip: '10.0.0.1', check_name: '操作系统版本', severity: 'warning', status: 'warning', message: '未识别为麒麟系统: ubuntu 22.04', detail: '可能存在软件包不兼容风险' },
      { id: 2, hostname: 'worker-1', ip: '10.0.0.2', check_name: '磁盘', severity: 'warning', status: 'warning', message: '根分区可用: 2048 MB', detail: '建议清理磁盘空间' },
      { id: 3, hostname: 'worker-2', check_name: '磁盘', severity: 'warning', status: 'fail', message: '根分区可用: 1024 MB', detail: '建议至少 10240 MB' },
      { id: 4, hostname: 'worker-3', check_name: '磁盘', severity: 'warning', status: 'pass', message: '空间充足' }
    ] });
    const { router, wrapper } = await mountAt(PrecheckView, '/cluster-install/42/precheck', { clusterId: 42 });
    await wrapper.get('[data-testid="start-precheck"]').trigger('click');
    FakeEventSource.instances[0].emit('precheck.result', {});
    await flushPromises();
    expect(wrapper.find('[data-testid="confirm-precheck"]').exists()).toBe(false);
    FakeEventSource.instances[0].emit('job.status', { payload: { status: 'success' } });
    await flushPromises();

    expect(router.currentRoute.value.fullPath).toBe('/cluster-install/42/precheck');
    const warnings = wrapper.get('[data-testid="precheck-warnings"]');
    expect(warnings.text()).toContain('发现 3 项警告');
    const table = wrapper.get('[data-testid="precheck-results"]');
    expect(table.findAll('tbody tr')).toHaveLength(3);
    expect(table.text()).toContain('cp-1');
    expect(table.text()).toContain('10.0.0.1');
    expect(table.text()).toContain('可能存在软件包不兼容风险');
    expect(table.text()).toContain('建议清理磁盘空间');
    expect(table.text()).toContain('建议至少 10240 MB');
    expect(wrapper.text()).not.toContain('空间充足');
    expect(wrapper.get('[data-testid="confirm-precheck"]').text()).toBe('我已了解风险，继续安装');
    expect(startInstall).not.toHaveBeenCalled();
    await wrapper.get('[data-testid="confirm-precheck"]').trigger('click');
    await flushPromises();
    expect(router.currentRoute.value.fullPath).toBe('/cluster-install/42/confirm');
    expect(startInstall).not.toHaveBeenCalled();
  });

  it('刷新已成功的预检查仍需确认警告，重新检查后清除上次确认入口', async () => {
    listJobs.mockResolvedValue({ items: [{ id: 81, job_type: 'precheck', status: 'success' }] });
    getPrecheckResults.mockResolvedValue({ items: [{ id: 1, hostname: 'cp-1', check_name: '磁盘', severity: 'warning', status: 'warning', message: '磁盘空间不足' }] });
    startPrecheck.mockResolvedValue({ job_id: 82 });
    const { router, wrapper } = await mountAt(PrecheckView, '/cluster-install/42/precheck', { clusterId: 42 });
    expect(wrapper.get('[data-testid="precheck-results"]').text()).toContain('磁盘空间不足');
    expect(router.currentRoute.value.fullPath).toBe('/cluster-install/42/precheck');
    await wrapper.get('[data-testid="start-precheck"]').trigger('click');
    await flushPromises();
    expect(wrapper.find('[data-testid="confirm-precheck"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="precheck-warnings"]').exists()).toBe(false);
    FakeEventSource.instances[0].emit('job.status', { payload: { status: 'success' } });
    await flushPromises();
    expect(router.currentRoute.value.fullPath).toBe('/cluster-install/42/precheck');
    expect(wrapper.get('[data-testid="confirm-precheck"]').exists()).toBe(true);
  });

  it.each(['failed', 'success'])('存在阻断失败时，即使任务状态为 %s 也不能确认继续', async status => {
    listJobs.mockResolvedValue({ items: [{ id: 81, job_type: 'precheck', status }] });
    getPrecheckResults.mockResolvedValue({ items: [
      { id: 1, hostname: 'cp-1', check_name: '磁盘', severity: 'warning', status: 'warning', message: '磁盘空间不足' },
      { id: 2, hostname: 'cp-1', check_name: 'CPU', severity: 'error', status: 'fail', message: 'CPU 不足' }
    ] });
    const { router, wrapper } = await mountAt(PrecheckView, '/cluster-install/42/precheck', { clusterId: 42 });
    expect(wrapper.get('[data-testid="precheck-results"]').text()).toContain('磁盘空间不足');
    const confirm = wrapper.find('[data-testid="confirm-precheck"]');
    if (confirm.exists()) {
      expect(confirm.attributes('disabled')).toBeDefined();
      await confirm.trigger('click');
    }
    expect(router.currentRoute.value.fullPath).toBe('/cluster-install/42/precheck');
  });

  it('最终结果读取失败时停留并重试，防止尚未读取的警告被跳过', async () => {
    startPrecheck.mockResolvedValue({ job_id: 81 });
    getPrecheckResults.mockRejectedValueOnce(new Error('结果读取失败'));
    const { router, wrapper } = await mountAt(PrecheckView, '/cluster-install/42/precheck', { clusterId: 42 });
    await wrapper.get('[data-testid="start-precheck"]').trigger('click');
    FakeEventSource.instances[0].emit('job.status', { payload: { status: 'success' } });
    await flushPromises();
    expect(wrapper.get('[role="alert"]').text()).toContain('结果读取失败');
    expect(router.currentRoute.value.fullPath).toBe('/cluster-install/42/precheck');
    expect(wrapper.find('[data-testid="confirm-precheck"]').exists()).toBe(false);

    listJobs.mockResolvedValue({ items: [{ id: 81, job_type: 'precheck', status: 'success' }] });
    getPrecheckResults.mockResolvedValue({ items: [{ id: 1, hostname: 'cp-1', check_name: '操作系统版本', severity: 'warning', status: 'warning', message: '非麒麟系统' }] });
    await wrapper.get('[role="alert"] button').trigger('click');
    await flushPromises();
    expect(wrapper.get('[data-testid="precheck-results"]').text()).toContain('非麒麟系统');
    expect(router.currentRoute.value.fullPath).toBe('/cluster-install/42/precheck');
  });

  it('迟到的运行中结果不能覆盖最终警告清单', async () => {
    startPrecheck.mockResolvedValue({ job_id: 81 });
    let resolveEarlier;
    getPrecheckResults.mockImplementationOnce(() => new Promise(resolve => { resolveEarlier = resolve; }));
    getPrecheckResults.mockResolvedValueOnce({ items: [{ id: 1, hostname: 'cp-1', check_name: '磁盘', severity: 'warning', status: 'warning', message: '磁盘空间不足' }] });
    const { router, wrapper } = await mountAt(PrecheckView, '/cluster-install/42/precheck', { clusterId: 42 });
    await wrapper.get('[data-testid="start-precheck"]').trigger('click');
    const stream = FakeEventSource.instances[0];
    stream.emit('precheck.result', {});
    stream.emit('job.status', { payload: { status: 'success' } });
    await flushPromises();
    resolveEarlier({ items: [] });
    await flushPromises();
    expect(wrapper.get('[data-testid="precheck-results"]').text()).toContain('磁盘空间不足');
    expect(router.currentRoute.value.fullPath).toBe('/cluster-install/42/precheck');
  });

  it('默认只展示警告和异常，正常项通过下拉按钮展开和收起，重新预检查恢复收起', async () => {
    listJobs.mockResolvedValue({ items: [{ id: 81, job_type: 'precheck', status: 'success' }] });
    startPrecheck.mockResolvedValue({ job_id: 82 });
    getPrecheckResults.mockResolvedValue({ items: [
      { id: 1, hostname: 'cp-1', check_name: 'CPU', severity: 'error', status: 'pass', message: 'CPU 正常' },
      { id: 2, hostname: 'cp-1', check_name: '磁盘', severity: 'warning', status: 'warning', message: '磁盘警告' },
      { id: 3, hostname: 'worker-1', check_name: 'SSH', severity: 'error', status: 'success', message: 'SSH 正常' },
      { id: 4, hostname: 'worker-2', check_name: '内存', severity: 'error', status: 'fail', message: '内存不足' },
      { id: 5, hostname: 'worker-3', check_name: '系统环境', severity: 'error', status: 'error', message: '环境异常' }
    ] });
    const { router, wrapper } = await mountAt(PrecheckView, '/cluster-install/42/precheck', { clusterId: 42 });
    expect(wrapper.get('[data-testid="start-precheck"]').text()).toBe('预检查');
    expect(wrapper.get('[data-testid="precheck-results"]').findAll('tbody tr')).toHaveLength(3);
    expect(wrapper.text()).toContain('磁盘警告');
    expect(wrapper.text()).toContain('内存不足');
    expect(wrapper.text()).toContain('环境异常');
    expect(wrapper.text()).not.toContain('CPU 正常');
    expect(wrapper.text()).not.toContain('SSH 正常');
    const toggle = wrapper.get('[data-testid="toggle-normal-precheck-results"]');
    expect(toggle.text()).toBe('查看所有（5）');
    expect(toggle.attributes('aria-expanded')).toBe('false');
    await toggle.trigger('click');
    expect(toggle.text()).toBe('收起正常项（2）');
    expect(toggle.attributes('aria-expanded')).toBe('true');
    expect(wrapper.get('[data-testid="precheck-results"]').findAll('tbody tr')).toHaveLength(5);
    expect(wrapper.text()).toContain('CPU 正常');
    expect(wrapper.text()).toContain('SSH 正常');
    expect(wrapper.findAll('.precheck-result-message').filter(message => message.text() === '磁盘警告')).toHaveLength(1);
    await toggle.trigger('click');
    expect(wrapper.get('[data-testid="precheck-results"]').findAll('tbody tr')).toHaveLength(3);
    expect(wrapper.text()).not.toContain('CPU 正常');
    await toggle.trigger('click');
    await wrapper.get('[data-testid="start-precheck"]').trigger('click');
    await flushPromises();
    FakeEventSource.instances[0].emit('job.status', { payload: { status: 'success' } });
    await flushPromises();
    expect(wrapper.get('[data-testid="toggle-normal-precheck-results"]').attributes('aria-expanded')).toBe('false');
    expect(wrapper.get('[data-testid="precheck-results"]').findAll('tbody tr')).toHaveLength(3);
    expect(router.currentRoute.value.fullPath).toBe('/cluster-install/42/precheck');
  });

  it('只有正常结果时默认收起，仍可展开查看全部通过项', async () => {
    listJobs.mockResolvedValue({ items: [{ id: 81, job_type: 'precheck', status: 'success' }] });
    const { wrapper } = await mountAt(PrecheckView, '/cluster-install/42/precheck', { clusterId: 42 });
    expect(wrapper.find('[data-testid="precheck-results"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="precheck-warnings"]').exists()).toBe(false);
    expect(wrapper.text()).toContain('当前已返回的检查项均正常');
    expect(wrapper.text()).not.toContain('麒麟系统');
    await wrapper.get('[data-testid="toggle-normal-precheck-results"]').trigger('click');
    expect(wrapper.get('[data-testid="precheck-results"]').text()).toContain('麒麟系统');
    expect(wrapper.get('[data-testid="confirm-precheck"]').attributes('disabled')).toBeUndefined();
  });

  it.each(['failed', 'error', 'unknown'])('异常状态 %s 默认可见且阻止继续安装', async status => {
    listJobs.mockResolvedValue({ items: [{ id: 81, job_type: 'precheck', status: 'success' }] });
    getPrecheckResults.mockResolvedValue({ items: [{ id: 1, hostname: 'cp-1', check_name: '系统环境', severity: 'error', status, message: '需要处理的异常' }] });
    const { router, wrapper } = await mountAt(PrecheckView, '/cluster-install/42/precheck', { clusterId: 42 });
    expect(wrapper.get('[data-testid="precheck-results"]').text()).toContain('需要处理的异常');
    expect(wrapper.find('[data-testid="toggle-normal-precheck-results"]').exists()).toBe(false);
    expect(wrapper.get('[data-testid="confirm-precheck"]').attributes('disabled')).toBeDefined();
    expect(router.currentRoute.value.fullPath).toBe('/cluster-install/42/precheck');
  });

  it('安装概览从开始安装入口进入预检查页', async () => {
    getCluster.mockResolvedValue({ id: 42, name: '生产集群', status: 'draft', configuration_locked: false });
    listJobs.mockResolvedValue({ items: [] });
    const { router, wrapper } = await mountAt(InstallOverviewView, '/cluster-install/42/overview');

    await wrapper.get('[data-testid="start-install-from-overview"]').trigger('click');
    await flushPromises();

    expect(router.currentRoute.value.fullPath).toBe('/cluster-install/42/precheck');
  });

  it('安装概览不在顶部提供组件管理和恢复入口，维护页仍保持独立路由', async () => {
    getCluster.mockResolvedValue({ id: 42, name: '生产集群', status: 'installed', configuration_locked: true });
    listJobs.mockResolvedValue({ items: [] });
    const { router, wrapper } = await mountAt(InstallOverviewView, '/cluster-install/42/overview');

    expect(wrapper.get('[data-testid="start-install-from-overview"]').attributes('disabled')).toBeDefined();
    expect(wrapper.find('.page-header [data-testid="component-management-from-overview"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="cluster-recovery-from-overview"]').exists()).toBe(false);
    expect(wrapper.get('[data-testid="component-management-from-overview"]').attributes('href')).toBe('/cluster-install/42/components');
    expect(wrapper.text()).toContain('Kubemate 组件管理');
    expect(wrapper.get('#install-history-title').text()).toBe('安装与组件管理任务记录');
    expect(router.resolve('/cluster-recovery/42').name).toBe('recovery-overview');
  });

  it('初次安装失败但配置仍锁定时不在安装概览显示恢复入口', async () => {
    getCluster.mockResolvedValue({ id: 42, name: '生产集群', status: 'install_failed', configuration_locked: true });
    listJobs.mockResolvedValue({ items: [{ id: 88, cluster_id: 42, job_type: 'install', status: 'failed' }] });
    const { wrapper } = await mountAt(InstallOverviewView, '/cluster-install/42/overview');

    expect(wrapper.find('[data-testid="cluster-recovery-from-overview"]').exists()).toBe(false);
  });

  it('存量集群可从安装概览进入 Kubemate 组件管理页面，不直接启动任务', async () => {
    getCluster.mockResolvedValue({ id: 42, name: '生产集群', status: 'installed', configuration_locked: true });
    listJobs.mockResolvedValue({ items: [] });
    const { router, wrapper } = await mountAt(InstallOverviewView, '/cluster-install/42/overview');

    const componentManagementLink = wrapper.get('[data-testid="component-management-from-overview"]');
    expect(componentManagementLink.text()).toBe('进入组件管理');
    expect(componentManagementLink.attributes('href')).toBe('/cluster-install/42/components');
    await componentManagementLink.trigger('click');
    await flushPromises();

    expect(startComponentInstall).not.toHaveBeenCalled();
    expect(router.currentRoute.value.fullPath).toBe('/cluster-install/42/components');
  });

  it.each(['pending', 'running'])('节点测试 %s 时安装概览禁止基础安装但保留组件管理入口', async status => {
    getCluster.mockResolvedValue({ id: 42, name: '生产集群', status: 'installed', configuration_locked: true });
    listJobs.mockResolvedValue({ items: [{ id: 124, cluster_id: 42, job_type: 'node_test', status }] });
    const { router, wrapper } = await mountAt(InstallOverviewView, '/cluster-install/42/overview');
    expect(wrapper.get('[data-testid="start-install-from-overview"]').attributes('disabled')).toBeDefined();
    expect(wrapper.get('[data-testid="component-management-from-overview"]').attributes('href')).toBe('/cluster-install/42/components');
    expect(wrapper.get('.inline-state').text()).toContain('节点测试正在执行');
    expect(wrapper.get('.inline-state a').attributes('href')).toBe('/cluster-install/42/jobs/124');
    await wrapper.get('[data-testid="component-management-from-overview"]').trigger('click');
    await flushPromises();
    expect(startComponentInstall).not.toHaveBeenCalled();
    expect(router.currentRoute.value.name).toBe('component-management');
  });

  it.each([
    ['install', '返回安装概览', '/cluster-install/42/overview', '集群安装', '/cluster-install'],
    ['component_install', '返回组件管理', '/cluster-install/42/components', '组件管理', '/cluster-install/42/components'],
    ['component_uninstall', '返回组件管理', '/cluster-install/42/components', '组件管理', '/cluster-install/42/components'],
    ['component_reinstall', '返回组件管理', '/cluster-install/42/components', '组件管理', '/cluster-install/42/components'],
    ['component_deploy', '返回组件管理', '/cluster-install/42/components', '组件管理', '/cluster-install/42/components'],
    ['reset', '返回恢复及重置', '/cluster-recovery/42', '集群恢复及重置', '/cluster-recovery'],
    ['restore', '返回恢复及重置', '/cluster-recovery/42', '集群恢复及重置', '/cluster-recovery']
  ])('%s 任务提供对应模块的返回入口', async (jobType, backLabel, backPath, breadcrumbLabel, toolbarPath) => {
    getJob.mockResolvedValue({ id: 125, cluster_id: 42, job_type: jobType, status: 'success' });
    getCluster.mockResolvedValue({ id: 42, name: '生产集群' });
    getJobSteps.mockResolvedValue({ items: [] });
    getJobLogs.mockResolvedValue({ items: [] });
    listNodes.mockResolvedValue({ items: [] });
    const { router, wrapper } = await mountAt(JobExecutionView, '/cluster-install/42/jobs/125');
    expect(wrapper.get('.execution-breadcrumb a').text()).toBe(breadcrumbLabel);
    expect(wrapper.get('.execution-breadcrumb a').attributes('href')).toBe(toolbarPath);
    expect(wrapper.get('.execution-toolbar > a').attributes('href')).toBe(toolbarPath);
    const back = wrapper.get('.execution-stage-footer .back-link');
    expect(back.text()).toBe(backLabel);
    expect(back.attributes('href')).toBe(backPath);
    await back.trigger('click');
    await flushPromises();
    expect(router.currentRoute.value.fullPath).toBe(backPath);
  });

  it('确认页展示目标信息，只有点击开始安装才创建任务并跳转', async () => {
    getCluster.mockResolvedValue({ id: 42, name: '生产集群', k8s_version: '1.30.14', kubernetes_work_dir: '/data/k8s_install' });
    listNodes.mockResolvedValue({ items: [
      { id: 1, hostname: 'production-control-plane-registry-01', ip: '10.0.0.1', roles: ['control_plane', 'registry', 'nfs_server'], node_test_status: 'success' },
      { id: 2, hostname: 'worker-1', ip: '10.0.0.2', roles: ['worker'], node_test_status: 'success' }
    ] });
    getClusterSettings.mockResolvedValue({ paths: { install_media: '/opt/kf/media' }, advanced: { max_parallel_nodes: 2 } });
    getInstallPlan.mockResolvedValue({ items: [
      { key: '10-setup-yum-source', name: '配置 Kubernetes YUM 源', order: 1, stage_key: 'host_preparation', stage_name: '主机与软件源准备', stage_order: 1, step_order_in_stage: 1, target_scope: 'primary_control_plane' },
      { key: '32-configure-nfs-exports', name: '配置 NFS exports', order: 16, stage_key: 'nfs', stage_name: '部署 NFS 组件', stage_order: 6, step_order_in_stage: 1, target_scope: 'nfs_server' },
      { key: '32-install-nfs', name: '安装 NFS Provisioner', order: 17, stage_key: 'nfs', stage_name: '部署 NFS 组件', stage_order: 6, step_order_in_stage: 2, target_scope: 'primary_control_plane' },
      { key: '32-mount-nfs-workers', name: '挂载 NFS 工作节点', order: 18, stage_key: 'nfs', stage_name: '部署 NFS 组件', stage_order: 6, step_order_in_stage: 3, target_scope: 'workers' }
    ] });
    listJobs.mockResolvedValue({ items: [{ id: 80, cluster_id: 42, job_type: 'precheck', status: 'success' }] });
    startInstall.mockResolvedValue({ job_id: 99, status: 'pending' });

    const { router, wrapper } = await mountAt(InstallConfirmView, '/cluster-install/42/confirm');

    expect(wrapper.text()).toContain('生产集群');
    expect(wrapper.text()).toContain('1.30.14');
    expect(wrapper.text()).toContain('2 个节点');
    expect(wrapper.get('[data-testid="confirm-node-1"]').text()).toContain('production-control-plane-registry-01');
    expect(wrapper.get('[data-testid="confirm-node-1"]').text()).toContain('10.0.0.1');
    expect(wrapper.get('[data-testid="confirm-node-1"]').findAll('.node-role-card').map(role => role.text())).toEqual(['控制节点', '镜像仓库', 'NFS 服务器']);
    expect(wrapper.get('[data-testid="confirm-node-1"]').findAll('.node-role-card svg[aria-hidden="true"]')).toHaveLength(3);
    expect(wrapper.get('[data-testid="confirm-node-2"] .node-role-card').text()).toBe('工作节点');
    expect(wrapper.get('[data-testid="confirm-node-1"]').text()).toContain('免密已验证');
    expect(wrapper.get('[data-testid="confirm-node-2"]').text()).toContain('10.0.0.2');
    expect(wrapper.text()).toContain('2 个单元、4 个步骤');
    expect(wrapper.text()).toContain('部署 NFS 组件');
    expect(wrapper.findAll('[data-testid="planned-component-versions"] li')).toHaveLength(3);
    expect(startInstall).not.toHaveBeenCalled();

    await wrapper.get('[data-testid="deployment-unit-nfs"]').trigger('click');
    expect(wrapper.text()).toContain('配置 NFS exports');
    expect(wrapper.text()).toContain('安装 NFS Provisioner');
    expect(wrapper.text()).toContain('挂载 NFS 工作节点');

    await wrapper.get('[data-testid="confirm-install-risk"] input').setValue(true);
    await wrapper.get('[data-testid="start-install"]').trigger('click');
    await flushPromises();
    expect(startInstall).not.toHaveBeenCalled();
    expect(document.body.textContent).toContain('本次确认版本');
    expect(document.querySelectorAll('.el-dialog .component-version-list li')).toHaveLength(3);
    expect(document.body.textContent).toContain('1.7.18');
    expect(document.body.textContent).toContain('1.30.2.7');
    document.querySelector('[data-testid="cancel-install-confirmation"]').click();
    await flushPromises();
    expect(startInstall).not.toHaveBeenCalled();
    await wrapper.get('[data-testid="start-install"]').trigger('click');
    await flushPromises();
    document.querySelector('[data-testid="submit-install-confirmation"]').click();
    await flushPromises();
    expect(startInstall).toHaveBeenCalledWith('42', '0a58d402-2c2c-4dfb-9eb8-0f62d0242401', [
      '10-setup-yum-source', '32-configure-nfs-exports', '32-install-nfs', '32-mount-nfs-workers'
    ]);
    expect(router.currentRoute.value.fullPath).toBe('/cluster-install/42/jobs/99');
  });

  it('组件版本加载失败时显示错误，不允许开始安装', async () => {
    getCluster.mockResolvedValue({ id: 42, name: '生产集群', k8s_version: '1.30.14' });
    listNodes.mockResolvedValue({ items: [{ id: 1, hostname: 'cp-1', ip: '10.0.0.1', roles: ['control_plane'] }] });
    getClusterSettings.mockResolvedValue({ paths: {} });
    listJobs.mockResolvedValue({ items: [{ id: 80, job_type: 'precheck', status: 'success' }] });
    getInstallPreview.mockRejectedValue(new Error('介质版本无法确认'));
    const { wrapper } = await mountAt(InstallConfirmView, '/cluster-install/42/confirm');
    expect(wrapper.text()).toContain('介质版本无法确认');
    expect(wrapper.find('[data-testid="start-install"]').exists()).toBe(false);
    expect(startInstall).not.toHaveBeenCalled();
  });

  it('默认全选，仅通过行尾子步骤复选框选择，二次确认只提交选中的步骤', async () => {
    getCluster.mockResolvedValue({ id: 42, name: '特殊环境集群' });
    listNodes.mockResolvedValue({ items: [{ id: 1, hostname: 'cp-1', ip: '10.0.0.1', roles: ['control_plane'] }] });
    getClusterSettings.mockResolvedValue({ paths: {} });
    listJobs.mockResolvedValue({ items: [{ id: 80, job_type: 'precheck', status: 'success' }] });
    getInstallPlan.mockResolvedValue({ items: [
      { key: 'runtime', name: '安装容器运行时', stage_key: 'runtime', stage_name: '容器运行时', order: 1 },
      { key: 'nfs-exports', name: '配置 NFS exports', stage_key: 'nfs', stage_name: 'NFS 组件', order: 2 },
      { key: 'nfs-provisioner', name: '安装 NFS Provisioner', stage_key: 'nfs', stage_name: 'NFS 组件', order: 3 }
    ] });
    startInstall.mockResolvedValue({ job_id: 99 });
    const { wrapper } = await mountAt(InstallConfirmView, '/cluster-install/42/confirm');
    const selection = () => wrapper.get('[data-testid="install-step-selection-summary"]').text();
    expect(selection()).toBe('将执行 3 个步骤，跳过 0 个步骤。');
    expect(wrapper.get('[data-testid="check-all-install-steps"] input').element.checked).toBe(true);
    expect(wrapper.find('[data-testid^="check-unit-"]').exists()).toBe(false);

    await wrapper.get('[data-testid="confirm-install-risk"] input').setValue(true);
    await wrapper.get('[data-testid="deployment-unit-nfs"]').trigger('click');
    await wrapper.get('[data-testid="check-step-nfs-exports"] input').setValue(false);
    expect(selection()).toBe('将执行 2 个步骤，跳过 1 个步骤。');
    expect(wrapper.get('[data-testid="deployment-unit-nfs"]').text()).toContain('已选 1 / 2 个步骤');
    expect(wrapper.get('[data-testid="check-all-install-steps"] input').element.indeterminate).toBe(true);
    expect(wrapper.get('[data-testid="confirm-install-risk"] input').element.checked).toBe(false);
    expect(wrapper.get('[data-testid="start-install"]').attributes('disabled')).toBeDefined();
    expect(wrapper.text()).toContain('本次跳过');

    await wrapper.get('[data-testid="check-step-nfs-exports"] input').setValue(true);
    expect(selection()).toBe('将执行 3 个步骤，跳过 0 个步骤。');
    await wrapper.get('[data-testid="check-step-nfs-exports"] input').setValue(false);
    await wrapper.get('[data-testid="check-step-nfs-provisioner"] input').setValue(false);
    expect(selection()).toBe('将执行 1 个步骤，跳过 2 个步骤。');
    await wrapper.get('[data-testid="check-all-install-steps"] input').setValue(true);
    await wrapper.get('[data-testid="check-all-install-steps"] input').setValue(false);
    await wrapper.get('[data-testid="confirm-install-risk"] input').setValue(true);
    expect(selection()).toBe('将执行 0 个步骤，跳过 3 个步骤。');
    expect(wrapper.get('[data-testid="start-install"]').attributes('disabled')).toBeDefined();
    expect(wrapper.text()).toContain('请至少选择一个安装步骤');

    await wrapper.get('[data-testid="check-all-install-steps"] input').setValue(true);
    await wrapper.get('[data-testid="check-step-nfs-exports"] input').setValue(false);
    await wrapper.get('[data-testid="check-step-nfs-provisioner"] input').setValue(false);
    await wrapper.get('[data-testid="confirm-install-risk"] input').setValue(true);
    await wrapper.get('[data-testid="start-install"]').trigger('click');
    await flushPromises();
    const skipped = document.querySelector('[data-testid="confirm-skipped-steps"]');
    expect(skipped.textContent).toContain('配置 NFS exports');
    expect(skipped.textContent).toContain('安装 NFS Provisioner');
    expect(skipped.textContent).not.toContain('安装容器运行时');
    expect(wrapper.get('[data-testid="check-step-nfs-exports"] input').element.disabled).toBe(true);
    expect(startInstall).not.toHaveBeenCalled();
    document.querySelector('[data-testid="submit-install-confirmation"]').click();
    document.querySelector('[data-testid="submit-install-confirmation"]').click();
    await flushPromises();
    expect(startInstall).toHaveBeenCalledTimes(1);
    expect(startInstall).toHaveBeenCalledWith('42', '0a58d402-2c2c-4dfb-9eb8-0f62d0242401', ['runtime']);
  });

  it('节点 IP 为空或非法时明确报错并禁止开始安装', async () => {
    getCluster.mockResolvedValue({ id: 42, name: '异常集群', k8s_version: '1.30.14' });
    listNodes.mockResolvedValue({ items: [
      { id: 1, hostname: 'missing-ip', ip: '', roles: ['control_plane'], node_test_status: 'success' },
      { id: 2, hostname: 'invalid-ip', ip: '10.0.0.999', roles: ['worker'], node_test_status: 'failed' }
    ] });
    getClusterSettings.mockResolvedValue({ paths: { install_media: '/opt/kf/media' } });
    getInstallPlan.mockResolvedValue({ items: [] });
    listJobs.mockResolvedValue({ items: [{ id: 80, cluster_id: 42, job_type: 'precheck', status: 'success' }] });

    const { wrapper } = await mountAt(InstallConfirmView, '/cluster-install/42/confirm');

    expect(wrapper.get('[data-testid="install-scope-error"]').text()).toContain('missing-ip、invalid-ip');
    expect(wrapper.get('[data-testid="confirm-node-1"]').text()).toContain('未配置');
    expect(wrapper.get('[data-testid="confirm-node-2"]').text()).toContain('免密未验证');
    await wrapper.get('[data-testid="confirm-install-risk"] input').setValue(true);
    expect(wrapper.get('[data-testid="start-install"]').attributes('disabled')).toBeDefined();
    await wrapper.get('[data-testid="start-install"]').trigger('click');
    expect(startInstall).not.toHaveBeenCalled();
  });

  it('执行页刷新时先恢复任务快照，再订阅实时事件', async () => {
    const order = [];
    getJob.mockImplementation(async () => { order.push('job'); return { id: 99, cluster_id: 42, job_type: 'install', status: 'running' }; });
    getCluster.mockImplementation(async () => { order.push('cluster'); return { id: 42, name: '生产集群', k8s_version: '1.30.14' }; });
    getJobSteps.mockImplementation(async () => { order.push('steps'); return { items: [
      { id: 10, name: '安装 containerd', order: 1, status: 'running', nodes: [{ id: 100, node_id: 1, hostname: 'cp-1', status: 'running', message: '正在安装' }] }
    ] }; });
    getJobLogs.mockImplementation(async () => { order.push('logs'); return { items: [{ id: 1, message: '任务已启动', created_at: '2026-07-15 15:00:00' }] }; });
    const OriginalEventSource = globalThis.EventSource;
    vi.stubGlobal('EventSource', class extends OriginalEventSource {
      constructor(url) { order.push('sse'); super(url); }
    });

    const { wrapper } = await mountAt(JobExecutionView, '/cluster-install/42/jobs/99');

    expect(order.slice(0, 4).sort()).toEqual(['cluster', 'job', 'logs', 'steps']);
    expect(order[4]).toBe('sse');
    expect(wrapper.text()).toContain('安装 containerd');
    expect(wrapper.text()).toContain('cp-1');
    expect(wrapper.text()).toContain('任务已启动');
    expect(FakeEventSource.instances[0].url).toBe('/api/jobs/99/events');

    FakeEventSource.instances[0].emit('node.status', { payload: { node_id: 1, hostname: 'cp-1', status: 'success', message: 'containerd 安装完成' } });
    await flushPromises();
    expect(wrapper.text()).toContain('containerd 安装完成');

    await wrapper.get('[data-testid="refresh-job-snapshot"]').trigger('click');
    await flushPromises();
    expect(FakeEventSource.instances).toHaveLength(2);
  });

  it('组件版本验证位于 etcd 备份之后，选中才在执行详情展示版本', async () => {
    getJob.mockResolvedValue({ id: 99, cluster_id: 42, job_type: 'install', status: 'success' });
    getCluster.mockResolvedValue({ id: 42, name: '生产集群' });
    getJobSteps.mockResolvedValue({ items: [
      { id: 10, name: '安装运行时', order: 1, stage_key: 'container_runtime', stage_order: 2, status: 'success', nodes: [] },
      { id: 44, name: '配置并验证 etcd 备份', order: 2, stage_key: 'etcd_backup', stage_order: 12, status: 'success', nodes: [] }
    ] });
    getJobLogs.mockResolvedValue({ items: [] });
    getJobComponentVersions.mockResolvedValue({ available: true, message: '实际检测结果', items: [
      { key: 'runtime:cp', name: 'containerd', target: 'cp-1', planned: '1.7.18', actual: '1.7.18', status: 'matched' }
    ] });
    const { wrapper } = await mountAt(JobExecutionView, '/cluster-install/42/jobs/99');

    expect(wrapper.findAll('.deployment-unit-toggle').map(button => button.attributes('data-testid'))).toEqual([
      'deployment-unit-container_runtime', 'deployment-unit-etcd_backup', 'deployment-unit-component-version-verification'
    ]);
    expect(wrapper.find('.installed-versions').exists()).toBe(false);
    expect(wrapper.get('.execution-hero-meta').text()).toContain('2 / 2 步骤');
    await wrapper.get('[data-testid="deployment-unit-component-version-verification"]').trigger('click');
    await wrapper.get('[data-testid="job-stage-component-version-verification"]').trigger('click');
    expect(wrapper.get('.execution-detail .installed-versions').text()).toContain('1.7.18');
    expect(wrapper.find('.execution-node-heading').exists()).toBe(false);
    expect(wrapper.find('.live-log-viewer').exists()).toBe(false);
    expect(wrapper.get('[data-testid="job-stage-component-version-verification"]').attributes('aria-current')).toBe('step');

    await wrapper.get('[data-testid="deployment-unit-etcd_backup"]').trigger('click');
    await wrapper.get('[data-testid="job-stage-44"]').trigger('click');
    expect(wrapper.find('.installed-versions').exists()).toBe(false);
    expect(wrapper.get('.execution-node-heading').text()).toContain('节点执行情况');
    expect(wrapper.find('.live-log-viewer').exists()).toBe(true);
  });

  it('安装结束后读取版本报告，存在不一致或未验证项时提示待核查', async () => {
    getJob.mockResolvedValue({ id: 99, cluster_id: 42, job_type: 'install', status: 'running' });
    getCluster.mockResolvedValue({ id: 42, name: '生产集群' });
    getJobSteps.mockResolvedValue({ items: [{ id: 44, name: '配置并验证 etcd 备份', order: 1, status: 'running', nodes: [] }] });
    getJobLogs.mockResolvedValue({ items: [] });
    const { wrapper } = await mountAt(JobExecutionView, '/cluster-install/42/jobs/99');
    expect(getJobComponentVersions).not.toHaveBeenCalled();
    expect(wrapper.get('[data-testid="deployment-unit-component-version-verification"]').text()).toContain('等待安装完成');

    getJob.mockResolvedValue({ id: 99, cluster_id: 42, job_type: 'install', status: 'success' });
    getJobComponentVersions.mockResolvedValue({ available: true, items: [
      { key: 'runtime:cp', name: 'containerd', planned: '1.7.18', actual: '1.7.19', status: 'mismatch' },
      { key: 'app:pod', name: 'Kubemate', planned: '1.30.2.7', actual: '', status: 'unverified' }
    ] });
    FakeEventSource.instances[0].emit('job.status', { payload: { status: 'success' } });
    await flushPromises();
    expect(getJobComponentVersions).toHaveBeenCalledTimes(1);
    expect(wrapper.get('[data-testid="deployment-unit-component-version-verification"]').text()).toContain('待核查');
    expect(wrapper.get('.execution-current-status').text()).toBe('安装成功');
  });

  it('历史任务未采集与版本查询失败明确显示，查询可单独重试', async () => {
    getJob.mockResolvedValue({ id: 99, cluster_id: 42, job_type: 'install', status: 'failed' });
    getCluster.mockResolvedValue({ id: 42, name: '生产集群' });
    getJobSteps.mockResolvedValue({ items: [] });
    getJobLogs.mockResolvedValue({ items: [] });
    getJobComponentVersions.mockRejectedValueOnce(new Error('暂时无法读取'));
    const { wrapper } = await mountAt(JobExecutionView, '/cluster-install/42/jobs/99');
    expect(wrapper.get('[data-testid="deployment-unit-component-version-verification"]').text()).toContain('读取失败');
    await wrapper.get('[data-testid="deployment-unit-component-version-verification"]').trigger('click');
    await wrapper.get('[data-testid="job-stage-component-version-verification"]').trigger('click');
    expect(wrapper.get('.installed-versions [role="alert"]').text()).toContain('暂时无法读取');

    getJobComponentVersions.mockResolvedValue({ available: false, items: [], message: '该历史任务未采集组件版本' });
    await wrapper.get('.installed-versions button').trigger('click');
    await flushPromises();
    expect(wrapper.get('.installed-versions').text()).toContain('该历史任务未采集组件版本');
    expect(wrapper.get('[data-testid="deployment-unit-component-version-verification"]').text()).toContain('未采集');
  });

  it('切换任务后忽略旧任务迟到的版本报告，组件任务不显示版本步骤', async () => {
    getJob.mockImplementation(async id => ({ id: Number(id), cluster_id: 42, job_type: Number(id) === 99 ? 'install' : 'component_deploy', status: 'success' }));
    getCluster.mockResolvedValue({ id: 42, name: '生产集群' });
    getJobSteps.mockResolvedValue({ items: [] });
    getJobLogs.mockResolvedValue({ items: [] });
    let resolveVersions;
    getJobComponentVersions.mockReturnValue(new Promise(resolve => { resolveVersions = resolve; }));
    const { router, wrapper } = await mountAt(JobExecutionView, '/cluster-install/42/jobs/99');
    await router.push('/cluster-install/42/jobs/100');
    await flushPromises();
    resolveVersions({ available: true, items: [{ key: 'old', name: '旧任务版本', status: 'matched' }] });
    await flushPromises();
    expect(wrapper.find('[data-testid="deployment-unit-component-version-verification"]').exists()).toBe(false);
    expect(wrapper.text()).not.toContain('旧任务版本');
  });

  it('两个安装任务之间切换时，迟到的旧版本结果不会覆盖新任务', async () => {
    getJob.mockImplementation(async id => ({ id: Number(id), cluster_id: 42, job_type: 'install', status: 'success' }));
    getCluster.mockResolvedValue({ id: 42, name: '生产集群' });
    getJobSteps.mockResolvedValue({ items: [] });
    getJobLogs.mockResolvedValue({ items: [] });
    let resolveOldVersions;
    getJobComponentVersions.mockReturnValueOnce(new Promise(resolve => { resolveOldVersions = resolve; }));
    getJobComponentVersions.mockResolvedValueOnce({ available: true, items: [
      { key: 'current', name: '新任务组件', actual: '2.0.0', status: 'matched' }
    ] });
    const { router, wrapper } = await mountAt(JobExecutionView, '/cluster-install/42/jobs/99');
    await router.push('/cluster-install/42/jobs/100');
    await flushPromises();
    resolveOldVersions({ available: true, items: [{ key: 'old', name: '旧任务组件', status: 'mismatch' }] });
    await flushPromises();
    await wrapper.get('[data-testid="deployment-unit-component-version-verification"]').trigger('click');
    await wrapper.get('[data-testid="job-stage-component-version-verification"]').trigger('click');
    expect(wrapper.get('.installed-versions').text()).toContain('新任务组件');
    expect(wrapper.get('.installed-versions').text()).not.toContain('旧任务组件');
    expect(wrapper.get('[data-testid="deployment-unit-component-version-verification"]').text()).toContain('全部一致');
  });

  it('执行中接收批量日志并按步骤归属展示，快照重放不重复', async () => {
    getJob.mockResolvedValue({ id: 106, cluster_id: 42, job_type: 'install', status: 'running' });
    getCluster.mockResolvedValue({ id: 42, name: '调试集群' });
    getJobSteps.mockResolvedValue({ items: [
      { id: 10, name: '安装运行时', order: 1, status: 'running', nodes: [] },
      { id: 20, name: '安装仓库', order: 2, status: 'pending', nodes: [] }
    ] });
    const first = { id: '106:runtime:1:0', stage_id: 10, node_id: 1, hostname: 'cp-1', message: '构建服务正在启动' };
    getJobLogs.mockResolvedValue({ items: [first] });
    const { wrapper } = await mountAt(JobExecutionView, '/cluster-install/42/jobs/106');
    FakeEventSource.instances[0].emit('log', { payload: { entries: [
      first,
      { id: '106:runtime:1:32', step_id: 10, node_id: 1, message: '服务已开始输出日志' },
      { id: '106:registry:1:0', stage_id: 20, node_id: 1, message: '仓库的独立日志' }
    ] } });
    await flushPromises();
    const viewer = wrapper.get('.live-log-viewer');
    expect(viewer.text().match(/构建服务正在启动/g)).toHaveLength(1);
    expect(viewer.text()).toContain('服务已开始输出日志');
    expect(viewer.text()).not.toContain('仓库的独立日志');
    wrapper.unmount();
  });

  it('首次订阅和重连补齐日志，保留快照读取期间的新输出', async () => {
    getJob.mockResolvedValue({ id: 107, cluster_id: 42, job_type: 'install', status: 'running' });
    getCluster.mockResolvedValue({ id: 42, name: '调试集群' });
    getJobSteps.mockResolvedValue({ items: [{ id: 10, name: '安装运行时', order: 1, status: 'running', nodes: [] }] });
    getJobLogs.mockResolvedValueOnce({ items: [] });
    let finishSnapshot;
    getJobLogs.mockImplementationOnce(() => new Promise((resolve) => { finishSnapshot = resolve; }));
    const { wrapper } = await mountAt(JobExecutionView, '/cluster-install/42/jobs/107');
    const stream = FakeEventSource.instances[0];
    const open = stream.onopen();
    stream.emit('log', { payload: { entries: [
      { id: '107:runtime:1:40', stage_id: 10, message: '快照请求期间的新输出' }
    ] } });
    finishSnapshot({ items: [{ id: '107:runtime:1:0', stage_id: 10, message: '首次订阅前的输出' }] });
    await open;
    await flushPromises();
    expect(wrapper.get('.live-log-viewer').text()).toContain('首次订阅前的输出');
    expect(wrapper.get('.live-log-viewer').text()).toContain('快照请求期间的新输出');

    stream.onerror();
    getJobLogs.mockResolvedValue({ items: [
      { id: '107:runtime:1:40', stage_id: 10, message: '快照请求期间的新输出' },
      { id: '107:runtime:1:80', stage_id: 10, message: '断线期间的输出' }
    ] });
    await stream.onopen();
    await flushPromises();
    expect(wrapper.get('.live-log-viewer').text()).toContain('断线期间的输出');
    expect(wrapper.get('.live-log-viewer').text().match(/快照请求期间的新输出/g)).toHaveLength(1);
    expect(FakeEventSource.instances).toHaveLength(1);
    wrapper.unmount();
  });

  it('安装失败时可以定位首个失败阶段和节点', async () => {
    getJob.mockResolvedValue({ id: 100, cluster_id: 42, job_type: 'install', status: 'failed' });
    getCluster.mockResolvedValue({ id: 42, name: '生产集群', k8s_version: '1.30.14' });
    getJobSteps.mockResolvedValue({ items: [
      { id: 10, name: '安装依赖', order: 1, stage_key: 'host_preparation', stage_name: '主机与软件源准备', stage_order: 1, step_order_in_stage: 1, status: 'success', nodes: [{ id: 101, node_id: 1, hostname: 'cp-1', status: 'success' }] },
      { id: 20, name: '安装 containerd', order: 2, stage_key: 'container_runtime', stage_name: '部署容器运行时', stage_order: 2, step_order_in_stage: 1, status: 'failed', nodes: [{ id: 201, node_id: 2, hostname: 'worker-1', status: 'failed', message: '软件包校验失败' }] }
    ] });
    getJobLogs.mockResolvedValue({ items: [] });
    const { wrapper } = await mountAt(JobExecutionView, '/cluster-install/42/jobs/100');

    expect(wrapper.get('[data-testid="deployment-unit-container_runtime"]').attributes('aria-expanded')).toBe('true');
    expect(wrapper.get('[data-testid="deployment-unit-host_preparation"]').attributes('aria-expanded')).toBe('false');
    expect(wrapper.text()).toContain('3 个单元 · 2 个步骤');
    await wrapper.get('[data-testid="locate-failure"]').trigger('click');
    await flushPromises();
    expect(wrapper.get('[data-testid="job-stage-20"]').classes()).toContain('is-selected');
    expect(wrapper.get('[data-testid="job-node-201"]').classes()).toContain('is-selected');
    expect(wrapper.text()).toContain('软件包校验失败');
  });

  it('失败安装仅提交一次续跑请求并跳转到新任务', async () => {
    getJob.mockResolvedValue({ id: 100, cluster_id: 42, job_type: 'install', status: 'failed', run_mode: 'normal' });
    getCluster.mockResolvedValue({ id: 42, name: '生产集群', k8s_version: '1.30.14' });
    getJobSteps.mockResolvedValue({ items: [] });
    getJobLogs.mockResolvedValue({ items: [] });
    let acceptResume;
    resumeInstallJob.mockReturnValue(new Promise((resolve) => { acceptResume = resolve; }));
    const { router, wrapper } = await mountAt(JobExecutionView, '/cluster-install/42/jobs/100');

    const button = wrapper.get('[data-testid="resume-install-job"]');
    expect(button.text()).toBe('断点续跑');
    expect(wrapper.get('[data-testid="rerun-install-job"]').text()).toBe('全量重跑');
    expect(wrapper.findAll('[data-testid="resume-install-job"]')).toHaveLength(1);
    expect(wrapper.get('.execution-hero [data-testid="resume-install-job"]').exists()).toBe(true);
    expect(wrapper.find('.execution-stage-footer [data-testid="resume-install-job"]').exists()).toBe(false);
    expect(wrapper.get('.execution-stage-scroll').attributes('tabindex')).toBe('0');
    await button.trigger('click');
    await button.trigger('click');
    expect(wrapper.get('[data-testid="rerun-install-job"]').attributes('disabled')).toBeDefined();
    await wrapper.get('[data-testid="rerun-install-job"]').trigger('click');
    expect(resumeInstallJob).toHaveBeenCalledTimes(1);
    expect(resumeInstallJob).toHaveBeenCalledWith(42, 100);
    expect(rerunInstallJob).not.toHaveBeenCalled();
    expect(startInstall).not.toHaveBeenCalled();

    acceptResume({ job_id: 101, source_job_id: 100, run_mode: 'resume' });
    await flushPromises();
    expect(router.currentRoute.value.fullPath).toBe('/cluster-install/42/jobs/101');
  });

  it('续跑失败时停留在来源任务并显示安全错误', async () => {
    getJob.mockResolvedValue({ id: 100, cluster_id: 42, job_type: 'component_install', status: 'partial_success' });
    getCluster.mockResolvedValue({ id: 42, name: '生产集群' });
    getJobSteps.mockResolvedValue({ items: [] });
    getJobLogs.mockResolvedValue({ items: [] });
    resumeInstallJob.mockRejectedValue(new Error('来源快照不匹配'));
    const { router, wrapper } = await mountAt(JobExecutionView, '/cluster-install/42/jobs/100');

    await wrapper.get('[data-testid="resume-install-job"]').trigger('click');
    await flushPromises();

    expect(router.currentRoute.value.fullPath).toBe('/cluster-install/42/jobs/100');
    expect(wrapper.get('[data-testid="resume-error"]').text()).toContain('来源快照不匹配');
  });

  it('成功任务不提供续跑入口，续跑任务可返回来源任务', async () => {
    getJob.mockResolvedValue({
      id: 101, cluster_id: 42, job_type: 'install', status: 'success',
      run_mode: 'resume', source_job_id: 100
    });
    getCluster.mockResolvedValue({ id: 42, name: '生产集群' });
    getJobSteps.mockResolvedValue({ items: [] });
    getJobLogs.mockResolvedValue({ items: [] });
    const { wrapper } = await mountAt(JobExecutionView, '/cluster-install/42/jobs/101');

    expect(wrapper.find('[data-testid="resume-install-job"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="rerun-install-job"]').exists()).toBe(false);
    expect(wrapper.text()).toContain('此任务由任务 #100 断点续跑创建');
    expect(wrapper.get('.job-lineage a').attributes('href')).toBe('/cluster-install/42/jobs/100');
  });

  it('全量重跑独立提交并互斥禁用两个按钮，新任务显示正确来源', async () => {
    getJob.mockImplementation(async (id) => ({
      id: Number(id), cluster_id: 42, job_type: 'component_install',
      status: Number(id) === 100 ? 'partial_success' : 'running',
      ...(Number(id) === 101 ? { source_job_id: 100, run_mode: 'rerun' } : {})
    }));
    getCluster.mockResolvedValue({ id: 42, name: '生产集群' });
    getJobSteps.mockResolvedValue({ items: [] });
    getJobLogs.mockResolvedValue({ items: [] });
    let acceptRerun;
    rerunInstallJob.mockReturnValue(new Promise((resolve) => { acceptRerun = resolve; }));
    const { router, wrapper } = await mountAt(JobExecutionView, '/cluster-install/42/jobs/100');

    const button = wrapper.get('[data-testid="rerun-install-job"]');
    await button.trigger('click');
    await button.trigger('click');
    expect(wrapper.get('[data-testid="resume-install-job"]').attributes('disabled')).toBeDefined();
    await wrapper.get('[data-testid="resume-install-job"]').trigger('click');
    expect(rerunInstallJob).toHaveBeenCalledTimes(1);
    expect(rerunInstallJob).toHaveBeenCalledWith(42, 100);
    expect(resumeInstallJob).not.toHaveBeenCalled();
    expect(startInstall).not.toHaveBeenCalled();

    acceptRerun({ job_id: 101, source_job_id: 100, run_mode: 'rerun' });
    await flushPromises();
    expect(router.currentRoute.value.fullPath).toBe('/cluster-install/42/jobs/101');
    expect(wrapper.text()).toContain('此任务由任务 #100 全量重跑创建');
    expect(wrapper.text()).toContain('全量重跑任务 · 来源 #100');
    expect(wrapper.find('[data-testid="rerun-install-job"]').exists()).toBe(false);
  });

  it('全量重跑失败保留来源页，显示错误并允许重新提交', async () => {
    getJob.mockResolvedValue({ id: 100, cluster_id: 42, job_type: 'install', status: 'interrupted' });
    getCluster.mockResolvedValue({ id: 42, name: '生产集群' });
    getJobSteps.mockResolvedValue({ items: [] });
    getJobLogs.mockResolvedValue({ items: [] });
    rerunInstallJob.mockRejectedValue(new Error('集群已有运行任务'));
    const { router, wrapper } = await mountAt(JobExecutionView, '/cluster-install/42/jobs/100');

    await wrapper.get('[data-testid="rerun-install-job"]').trigger('click');
    await flushPromises();

    expect(router.currentRoute.value.fullPath).toBe('/cluster-install/42/jobs/100');
    expect(wrapper.get('[data-testid="resume-error"]').text()).toContain('集群已有运行任务');
    expect(wrapper.get('[data-testid="resume-install-job"]').attributes('disabled')).toBeUndefined();
    expect(wrapper.get('[data-testid="rerun-install-job"]').attributes('disabled')).toBeUndefined();
  });

  it('断点复用记录与执行前验证跳过分别展示', async () => {
    getJob.mockResolvedValue({ id: 102, cluster_id: 42, job_type: 'install', status: 'running', run_mode: 'resume', source_job_id: 100 });
    getCluster.mockResolvedValue({ id: 42, name: '生产集群' });
    getJobSteps.mockResolvedValue({ items: [{
      id: 10, name: '集群健康检查', order: 1, status: 'skipped', status_reason: 'RESUME_SOURCE_SUCCEEDED',
      nodes: [{ id: 101, node_id: 1, hostname: 'cp-1', status: 'skipped', message: 'RESUME_SOURCE_SUCCEEDED' }]
    }] });
    getJobLogs.mockResolvedValue({ items: [] });
    const { wrapper } = await mountAt(JobExecutionView, '/cluster-install/42/jobs/102');

    expect(wrapper.text()).toContain('已完成并复用');
    expect(wrapper.text()).toContain('来源任务已完成，断点续跑复用完成记录');
    expect(wrapper.get('[data-testid="job-stage-10"] .step-status-icon').classes()).toContain('execution-tone--success');
  });

  it('区分前置验证跳过和依赖跳过，并显示安全阶段消息', async () => {
    getJob.mockResolvedValue({ id: 102, cluster_id: 42, job_type: 'install', status: 'failed' });
    getCluster.mockResolvedValue({ id: 42, name: '生产集群' });
    getJobSteps.mockResolvedValue({ items: [
      { id: 10, name: '镜像仓库', order: 1, status: 'skipped', status_reason: 'PREVERIFY_SATISFIED', nodes: [
        { id: 100, node_id: 1, hostname: 'cp-1', status: 'skipped', message: 'PREVERIFY_SATISFIED' }
      ] },
      { id: 20, name: '工作节点加入', order: 2, status: 'skipped', status_reason: 'JOB_ABORTED', nodes: [] }
    ] });
    getJobLogs.mockResolvedValue({ items: [] });
    const { wrapper } = await mountAt(JobExecutionView, '/cluster-install/42/jobs/102');

    expect(wrapper.text()).toContain('已验证并跳过');
    expect(wrapper.text()).toContain('执行前验证通过，已安全跳过安装');
    expect(wrapper.text()).toContain('因依赖跳过');
  });

  it('任务切换后忽略旧任务迟到的 SSE 事件', async () => {
    getJob.mockImplementation(async (jobId) => ({
      id: Number(jobId), cluster_id: 42, job_type: 'install', status: 'running'
    }));
    getCluster.mockResolvedValue({ id: 42, name: '生产集群' });
    getJobSteps.mockResolvedValue({ items: [{
      id: 10, name: '安装依赖', order: 1, status: 'running',
      nodes: [{ id: 100, node_id: 1, hostname: 'cp-1', status: 'running', message: '执行中' }]
    }] });
    getJobLogs.mockResolvedValue({ items: [] });
    const { router, wrapper } = await mountAt(JobExecutionView, '/cluster-install/42/jobs/103');
    const oldStream = FakeEventSource.instances[0];

    await router.push('/cluster-install/42/jobs/104');
    await flushPromises();
    oldStream.emit('node.status', { payload: { node_id: 1, status: 'failed', message: '旧任务迟到事件' } });
    oldStream.emit('log', { payload: { entries: [{ id: 'old-log', message: '旧任务迟到日志' }] } });
    await flushPromises();

    expect(wrapper.text()).not.toContain('旧任务迟到事件');
    expect(wrapper.text()).not.toContain('旧任务迟到日志');
    expect(wrapper.text()).toContain('执行中');
  });

  it('旧任务地址加载任务后重定向到包含集群 ID 的规范地址', async () => {
    getJob.mockResolvedValue({ id: 101, cluster_id: 42, job_type: 'install', status: 'success' });
    const { router } = await mountAt(JobExecutionView, '/jobs/101/execution');

    expect(router.currentRoute.value.fullPath).toBe('/cluster-install/42/jobs/101');
  });

  it('多节点使用可搜索下拉筛选日志，节点配置暂不可用时仍展示执行记录', async () => {
    getJob.mockResolvedValue({ id: 105, cluster_id: 42, job_type: 'install', status: 'success' });
    getCluster.mockResolvedValue({ id: 42, name: '测试集群' });
    listNodes.mockRejectedValue(new Error('配置暂不可用'));
    getJobSteps.mockResolvedValue({ items: [{ id: 10, name: '安装依赖', order: 1, status: 'success', nodes: [
      { id: 100, node_id: 1, hostname: 'cp-1', status: 'success' },
      ...Array.from({ length: 15 }, (_, index) => ({ id: 101 + index, node_id: 2 + index, hostname: `worker-${index + 1}`, status: 'success' }))
    ] }] });
    getJobLogs.mockResolvedValue({ items: [
      { id: 1, node_id: 1, stage_id: 10, message: '主控节点已就绪' },
      { id: 2, node_id: 2, stage_id: 10, message: '工作节点已就绪' }
    ] });
    const { wrapper } = await mountAt(JobExecutionView, '/cluster-install/42/jobs/105');
    expect(wrapper.find('[role="alert"]').exists()).toBe(false);
    const filter = wrapper.findComponent({ name: 'ElSelect' });
    expect(wrapper.find('.log-node-tabs').exists()).toBe(false);
    expect(filter.props('filterable')).toBe(true);
    expect(filter.props('placeholder')).toBe('全部节点（16 台）');
    filter.vm.$emit('update:modelValue', 2);
    await flushPromises();
    expect(wrapper.get('.live-log-viewer').text()).toContain('工作节点已就绪');
    expect(wrapper.get('.live-log-viewer').text()).not.toContain('主控节点已就绪');
    filter.vm.$emit('update:modelValue', '');
    await flushPromises();
    expect(wrapper.get('.live-log-viewer').text()).toContain('主控节点已就绪');
    wrapper.unmount();
  });
});
