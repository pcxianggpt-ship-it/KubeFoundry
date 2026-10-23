import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { describe, expect, it } from 'vitest';
import InstalledComponentVersions from './InstalledComponentVersions.vue';

describe('任务实际组件版本', () => {
  it('分别展示计划、实际版本与未验证，不用计划值填充实际值', async () => {
    const report = { available: true, collectedAt: '2026-10-21T17:00:00', message: '实际检测结果', items: [
      { key: 'runtime:cp', name: 'containerd', target: 'cp', planned: '1.7.18', actual: '1.7.19', status: 'mismatch', source: '节点命令' },
      { key: 'app:pod', name: 'Kubemate', target: 'pod', planned: '1.30.2.7', actual: '', status: 'unverified', source: 'Pod 状态' }
    ] };
    const wrapper = mount(InstalledComponentVersions, { props: { report }, global: { plugins: [ElementPlus] } });
    await flushPromises();
    expect(wrapper.text()).toContain('1.7.18');
    expect(wrapper.text()).toContain('1.7.19');
    expect(wrapper.text()).toContain('版本不一致');
    expect(wrapper.text()).toContain('未检测到');
    expect(wrapper.get('.version-summary').text()).toBe('一致 0 项 · 版本不一致 1 项 · 未验证 1 项');
    expect(wrapper.get('.version-evidence').attributes('open')).toBeUndefined();
    expect(wrapper.get('.version-evidence summary').text()).toBe('检测依据');
    wrapper.unmount();
  });
  it('历史任务明确显示未采集，查询失败可以重试', async () => {
    const wrapper = mount(InstalledComponentVersions, { props: { error: '暂时无法读取' }, global: { plugins: [ElementPlus] } });
    await flushPromises();
    await wrapper.get('button').trigger('click');
    expect(wrapper.emitted('retry')).toHaveLength(1);
    await wrapper.setProps({ error: '', report: { available: false, items: [], message: '该历史任务未采集组件版本' } });
    expect(wrapper.text()).toContain('该历史任务未采集组件版本');
    expect(wrapper.find('.installed-version-list').exists()).toBe(false);
    wrapper.unmount();
  });
  it('加载时保留明确提示并隐藏旧版本明细', () => {
    const wrapper = mount(InstalledComponentVersions, { props: { loading: true }, global: { plugins: [ElementPlus] } });
    expect(wrapper.get('[aria-label="正在加载已安装版本"]').exists()).toBe(true);
    expect(wrapper.find('.installed-version-list').exists()).toBe(false);
    wrapper.unmount();
  });
});
