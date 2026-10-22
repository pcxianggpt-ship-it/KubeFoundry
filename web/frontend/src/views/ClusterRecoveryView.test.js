import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { createMemoryHistory } from 'vue-router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import ClusterRecoveryView from './ClusterRecoveryView.vue';
import EtcdRestorePanel from '../components/deployment/EtcdRestorePanel.vue';
import { createAppRouter } from '../router';
import { getCluster, listJobs, listNodes, listEtcdBackups, listEtcdImports } from '../api/client';

vi.mock('../api/client', () => ({ getCluster: vi.fn(), listJobs: vi.fn(), listNodes: vi.fn(), listEtcdBackups: vi.fn(), restoreCluster: vi.fn(), listEtcdImports: vi.fn(), importEtcdSnapshot: vi.fn() }));
enableAutoUnmount(afterEach);

async function mountView() {
  const router = createAppRouter(createMemoryHistory());
  await router.push('/cluster-recovery/42');
  const wrapper = mount(ClusterRecoveryView, { global: { plugins: [ElementPlus, router] } });
  await flushPromises();
  return { router, wrapper };
}

describe('集群恢复及重置', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    listEtcdImports.mockResolvedValue([]);
    listEtcdBackups.mockResolvedValue({ items: [], restore_supported: true });
    getCluster.mockResolvedValue({ id: 42, name: '生产集群', configuration_locked: true, k8s_version: '1.30.14' });
    listNodes.mockResolvedValue({ items: [
      { id: 1, hostname: 'cp-1', ip: '10.0.0.1', roles: ['control_plane'] },
      { id: 2, hostname: '未完成配置', ip: '10.0.0.2', is_draft: true }
    ] });
    listJobs.mockResolvedValue({ items: [{ id: 80, job_type: 'install', status: 'failed' }] });
  });

  it('失败安装后可核对节点并进入强确认页，入口本身不执行重置', async () => {
    const { router, wrapper } = await mountView();
    expect(wrapper.text()).toContain('生产集群');
    expect(wrapper.text()).toContain('10.0.0.1');
    expect(wrapper.text()).not.toContain('未完成配置');
    await wrapper.get('[data-testid="reset-cluster"]').trigger('click');
    await flushPromises();
    expect(router.currentRoute.value.fullPath).toBe('/cluster-recovery/42/reset');
    wrapper.unmount();
  });

  it.each(['precheck', 'install', 'component_install', 'component_uninstall', 'component_reinstall', 'component_deploy', 'reset', 'restore', 'node_test'])('有 %s 任务时禁止重置和恢复', async jobType => {
    listJobs.mockResolvedValue({ items: [{ id: 81, job_type: jobType, status: 'running' }] });
    const { wrapper } = await mountView();
    expect(wrapper.get('[data-testid="reset-cluster"]').attributes('disabled')).toBeDefined();
    expect(wrapper.text()).toContain('集群有任务正在执行');
    expect(wrapper.findComponent(EtcdRestorePanel).props('busy')).toBe(true);
    expect(wrapper.get('.inline-state a').attributes('href')).toBe(
      ['reset', 'restore'].includes(jobType) ? '/cluster-recovery/42/jobs/81' : '/cluster-install/42/jobs/81');
    wrapper.unmount();
  });

  it.each(['unlocked', 'no-nodes'])('%s 时不能执行重置', async state => {
    if (state === 'unlocked') getCluster.mockResolvedValue({ id: 42, configuration_locked: false });
    else listNodes.mockResolvedValue({ items: [] });
    const { wrapper } = await mountView();
    expect(wrapper.get('[data-testid="reset-cluster"]').attributes('disabled')).toBeDefined();
    wrapper.unmount();
  });

  it('维护历史区分恢复和重置，按新到旧排列并进入维护任务页', async () => {
    listJobs.mockResolvedValue({ items: [
      { id: 80, job_type: 'reset', status: 'success' },
      { id: 82, job_type: 'install', status: 'failed' },
      { id: 81, job_type: 'reset', status: 'failed' },
      { id: 83, job_type: 'restore', status: 'success' }
    ] });
    const { wrapper } = await mountView();
    expect(wrapper.findAll('.cluster-row__action').map(link => link.attributes('href'))).toEqual([
      '/cluster-recovery/42/jobs/83', '/cluster-recovery/42/jobs/81', '/cluster-recovery/42/jobs/80'
    ]);
    expect(wrapper.findAll('[aria-labelledby="recovery-history-title"] tbody tr').map(row => row.findAll('td').slice(0, 2).map(cell => cell.text())))
      .toEqual([['#83', '恢复'], ['#81', '重置'], ['#80', '重置']]);
    wrapper.unmount();
  });

  it('等待中的节点测试也禁止新重置和恢复', async () => {
    listJobs.mockResolvedValue({ items: [{ id: 84, job_type: 'node_test', status: 'pending' }] });
    const { router, wrapper } = await mountView();
    await wrapper.get('[data-testid="reset-cluster"]').trigger('click');
    expect(router.currentRoute.value.name).toBe('recovery-overview');
    expect(wrapper.findComponent(EtcdRestorePanel).props('busy')).toBe(true);
  });

  it('加载失败时隐藏重置操作并可重试', async () => {
    listJobs.mockRejectedValueOnce(new Error('维护记录读取失败'));
    const { wrapper } = await mountView();
    expect(wrapper.get('[role="alert"]').text()).toContain('维护记录读取失败');
    expect(wrapper.find('[data-testid="reset-cluster"]').exists()).toBe(false);
    await wrapper.get('[role="alert"] button').trigger('click');
    await flushPromises();
    expect(wrapper.find('[data-testid="reset-cluster"]').exists()).toBe(true);
    wrapper.unmount();
  });

  it('切换集群后忽略前一个集群迟到的响应', async () => {
    let resolveOld;
    getCluster.mockReturnValueOnce(new Promise(resolve => { resolveOld = resolve; }));
    const { router, wrapper } = await mountView();
    getCluster.mockResolvedValue({ id: 43, name: '新集群', configuration_locked: true });
    await router.push('/cluster-recovery/43');
    await flushPromises();
    resolveOld({ id: 42, name: '旧集群', configuration_locked: true });
    await flushPromises();
    expect(wrapper.get('h1').text()).toBe('新集群');
    await wrapper.get('[data-testid="reset-cluster"]').trigger('click');
    await flushPromises();
    expect(router.currentRoute.value.fullPath).toBe('/cluster-recovery/43/reset');
    wrapper.unmount();
  });
});
