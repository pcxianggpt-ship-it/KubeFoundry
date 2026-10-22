import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import InstalledComponentVersions from './InstalledComponentVersions.vue';
import { getJobComponentVersions } from '../../api/client';
vi.mock('../../api/client', () => ({ getJobComponentVersions: vi.fn() }));

describe('任务实际组件版本', () => {
  beforeEach(() => vi.resetAllMocks());
  it('分别展示计划、实际版本与未验证，不用计划值填充实际值', async () => {
    getJobComponentVersions.mockResolvedValue({ available: true, collectedAt: '2026-10-21T17:00:00', message: '实际检测结果', items: [
      { key: 'runtime:cp', name: 'containerd', target: 'cp', planned: '1.7.18', actual: '1.7.19', status: 'mismatch', source: '节点命令' },
      { key: 'app:pod', name: 'Kubemate', target: 'pod', planned: '1.30.2.7', actual: '', status: 'unverified', source: 'Pod 状态' }
    ] });
    const wrapper = mount(InstalledComponentVersions, { props: { jobId: 99 }, global: { plugins: [ElementPlus] } });
    await flushPromises();
    expect(wrapper.text()).toContain('1.7.18');
    expect(wrapper.text()).toContain('1.7.19');
    expect(wrapper.text()).toContain('版本不一致');
    expect(wrapper.text()).toContain('未检测到');
    wrapper.unmount();
  });
  it('历史任务明确显示未采集，查询失败可以重试', async () => {
    getJobComponentVersions.mockRejectedValueOnce(new Error('暂时无法读取'));
    getJobComponentVersions.mockResolvedValue({ available: false, items: [], message: '该历史任务未采集组件版本' });
    const wrapper = mount(InstalledComponentVersions, { props: { jobId: 70 }, global: { plugins: [ElementPlus] } });
    await flushPromises();
    await wrapper.get('button').trigger('click');
    await flushPromises();
    expect(wrapper.text()).toContain('该历史任务未采集组件版本');
    expect(wrapper.find('.installed-version-list').exists()).toBe(false);
    wrapper.unmount();
  });
});
