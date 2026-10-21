import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { createMemoryHistory } from 'vue-router';
import { beforeEach, describe, expect, it, vi } from 'vitest';

import ResetConfirmView from './ResetConfirmView.vue';
import { createAppRouter } from '../router';
import { getCluster, listNodes, resetCluster } from '../api/client';

vi.mock('../api/client', () => ({
  getCluster: vi.fn(),
  listNodes: vi.fn(),
  resetCluster: vi.fn()
}));

async function mountView() {
  const router = createAppRouter(createMemoryHistory());
  await router.push('/cluster-install/42/reset');
  await router.isReady();
  const wrapper = mount(ResetConfirmView, { global: { plugins: [ElementPlus, router] } });
  await flushPromises();
  return { router, wrapper };
}

describe('ResetConfirmView', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    getCluster.mockResolvedValue({
      id: 42,
      name: '生产集群',
      kubernetes_work_dir: '/data/k8s_install',
      configuration_locked: true
    });
    listNodes.mockResolvedValue({ items: [
      { id: 1, hostname: 'cp-1', ip: '10.0.0.1', roles: ['control_plane', 'registry'] },
      { id: 2, hostname: 'worker-1', roles: ['worker'] }
    ] });
  });

  it('显示清理范围，只有完成强确认后才能提交远程重置', async () => {
    resetCluster.mockResolvedValue({ job_id: 91 });
    const { router, wrapper } = await mountView();

    expect(wrapper.text()).toContain('远程重置不可恢复');
    expect(wrapper.text()).toContain('10.0.0.1');
    expect(wrapper.text()).toContain('nerdctl 默认命名空间中的全部容器');
    expect(wrapper.text()).toContain('/data/k8s_install/04.registry');
    expect(wrapper.text()).toContain('失败或中断的最近安装任务');
    expect(wrapper.text()).toContain('安装记录证明 Helm 已执行');
    expect(wrapper.text()).toContain('受管基线配置已被人工修改');
    expect(wrapper.get('button.el-button--danger').attributes('disabled')).toBeDefined();

    await wrapper.get('.el-checkbox input').setValue(true);
    await wrapper.get('input[placeholder="RESET 生产集群"]').setValue('RESET 生产集群');
    await wrapper.get('button.el-button--danger').trigger('click');
    await flushPromises();

    expect(resetCluster).toHaveBeenCalledWith('42', true, 'RESET 生产集群');
    expect(router.currentRoute.value.fullPath).toBe('/cluster-recovery/42/jobs/91');
  });

  it('短语不匹配时保持提交按钮禁用', async () => {
    const { wrapper } = await mountView();
    await wrapper.get('.el-checkbox input').setValue(true);
    await wrapper.get('input[placeholder="RESET 生产集群"]').setValue('RESET 错误集群');

    expect(wrapper.get('button.el-button--danger').attributes('disabled')).toBeDefined();
    expect(resetCluster).not.toHaveBeenCalled();
  });

  it('切换集群时清除确认，加载失败时不能沿用旧范围', async () => {
    const { router, wrapper } = await mountView();
    await wrapper.get('.el-checkbox input').setValue(true);
    await wrapper.get('input[placeholder="RESET 生产集群"]').setValue('RESET 生产集群');
    getCluster.mockRejectedValueOnce(new Error('新集群读取失败'));
    await router.push('/cluster-recovery/43/reset');
    await flushPromises();
    expect(wrapper.get('[role="alert"]').text()).toContain('新集群读取失败');
    expect(wrapper.find('button.el-button--danger').exists()).toBe(false);
    getCluster.mockResolvedValue({ id: 43, name: '另一集群', configuration_locked: true });
    await wrapper.get('[role="alert"] button').trigger('click');
    await flushPromises();
    expect(wrapper.get('.el-checkbox input').element.checked).toBe(false);
    expect(wrapper.get('input[placeholder="RESET 另一集群"]').element.value).toBe('');
    expect(wrapper.get('button.el-button--danger').attributes('disabled')).toBeDefined();
    expect(resetCluster).not.toHaveBeenCalled();
  });
});
