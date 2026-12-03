import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { createMemoryHistory } from 'vue-router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import ComponentManagementView from './ComponentManagementView.vue';
import KubemateComponentsView from './KubemateComponentsView.vue';
import { createAppRouter } from '../router';
import { getCluster, listJobs } from '../api/client';

vi.mock('../api/client', () => ({ getCluster: vi.fn(), listJobs: vi.fn() }));
enableAutoUnmount(afterEach);

async function mountView(path = '/cluster-install/42/components') {
  const router = createAppRouter(createMemoryHistory());
  await router.push(path);
  await router.isReady();
  const wrapper = mount(ComponentManagementView, {
    global: { plugins: [ElementPlus, router], stubs: { KubemateComponentsView: true } }
  });
  await flushPromises();
  return { router, wrapper };
}

describe('ComponentManagementView', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    getCluster.mockResolvedValue({ id: 42, name: '生产集群', configuration_locked: true, kubernetes_work_dir: '/srv/k8s' });
    listJobs.mockResolvedValue({ items: [] });
  });

  it('独立路由恢复管理页，锁定的基础配置不阻止未安装组件编辑', async () => {
    const { router, wrapper } = await mountView();
    expect(router.currentRoute.value.name).toBe('component-management');
    expect(getCluster).toHaveBeenCalledWith('42');
    expect(listJobs).toHaveBeenCalledWith('42');
    expect(wrapper.text()).toContain('生产集群');
    const editor = wrapper.findComponent(KubemateComponentsView);
    expect(editor.props()).toMatchObject({ management: true, busy: false, locked: true, kubernetesWorkDir: '/srv/k8s' });
    editor.vm.$emit('saved');
    await flushPromises();
    expect(wrapper.text()).toContain('组件配置已保存');
    expect(router.currentRoute.value.name).toBe('component-management');
    editor.vm.$emit('job-created', { job_id: 71, status: 'pending', cluster_id: '42' });
    await flushPromises();
    expect(router.currentRoute.value.fullPath).toBe('/cluster-install/42/jobs/71');
    wrapper.unmount();
  });

  it.each(['install', 'component_install', 'component_uninstall', 'component_reinstall', 'component_deploy', 'precheck', 'reset', 'restore', 'node_test'])('%s 活跃任务禁用操作并提供任务入口', async jobType => {
    listJobs.mockResolvedValue({ items: [{ id: 81, cluster_id: 42, job_type: jobType, status: 'running' }] });
    const { wrapper } = await mountView();
    expect(wrapper.findComponent(KubemateComponentsView).props('busy')).toBe(true);
    expect(wrapper.get('[data-testid="active-component-job"]').attributes('href')).toBe(
      ['reset', 'restore'].includes(jobType) ? '/cluster-recovery/42/jobs/81' : '/cluster-install/42/jobs/81');
    wrapper.unmount();
  });

  it('任一只读接口失败时隐藏操作，刷新可重试', async () => {
    listJobs.mockRejectedValueOnce(new Error('任务状态读取失败'));
    const { wrapper } = await mountView();
    expect(wrapper.get('[role="alert"]').text()).toContain('任务状态读取失败');
    expect(wrapper.findComponent(KubemateComponentsView).exists()).toBe(false);
    await wrapper.get('[data-testid="refresh-component-management"]').trigger('click');
    await flushPromises();
    expect(wrapper.findComponent(KubemateComponentsView).exists()).toBe(true);
    wrapper.unmount();
  });

  it('单项任务受理后保留包含草稿的编辑器，并在任务结束后原地刷新', async () => {
    const { router, wrapper } = await mountView();
    const editor = wrapper.findComponent(KubemateComponentsView);
    editor.vm.$emit('job-created', { job_id: 71, status: 'pending', cluster_id: '42', preserve_drafts: true });
    await flushPromises();
    expect(router.currentRoute.value.name).toBe('component-management');
    expect(editor.props('busy')).toBe(true);
    expect(wrapper.get('[data-testid="active-component-job"]').attributes('href')).toBe('/cluster-install/42/jobs/71');
    expect(wrapper.get('[data-testid="active-component-job"]').attributes('target')).toBe('_blank');

    listJobs.mockResolvedValueOnce({ items: [{ id: 71, job_type: 'component_deploy', status: 'success' }] });
    await wrapper.get('[data-testid="refresh-component-management"]').trigger('click');
    await flushPromises();
    expect(wrapper.findComponent(KubemateComponentsView).vm).toBe(editor.vm);
    expect(editor.props()).toMatchObject({ busy: false, refreshVersion: 1 });
  });

  it('切换集群后忽略迟到响应和旧集群创建的任务', async () => {
    let rejectOld;
    getCluster.mockImplementation(id => id === '42'
      ? new Promise((resolve, reject) => { rejectOld = reject; })
      : Promise.resolve({ id: 43, name: '新集群', configuration_locked: true }));
    const { router, wrapper } = await mountView();
    await router.push('/cluster-install/43/components');
    await flushPromises();
    rejectOld(new Error('旧集群读取失败'));
    await flushPromises();
    expect(wrapper.text()).toContain('新集群');
    expect(wrapper.text()).not.toContain('旧集群读取失败');
    wrapper.findComponent(KubemateComponentsView).vm.$emit('job-created', { job_id: 71, cluster_id: '42' });
    await flushPromises();
    expect(router.currentRoute.value.fullPath).toBe('/cluster-install/43/components');
    wrapper.unmount();
  });
});
