import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import KubemateComponentsView from './KubemateComponentsView.vue';
import ComponentDeploymentDialog from '../components/deployment/ComponentDeploymentDialog.vue';
import { deployComponents, listComponents, listNodes, updateComponents } from '../api/client';

vi.mock('../api/client', () => ({ deployComponents: vi.fn(), listComponents: vi.fn(), listNodes: vi.fn(), updateComponents: vi.fn() }));
enableAutoUnmount(afterEach);
const baseline = [
  { key: 'kubemate', name: 'Kubemate 管理组件', enabled: false, available: true, status: 'not_installed', components: [], config: {} },
  { key: 'traefik', name: 'Traefik 网关', enabled: true, available: true, status: 'installed', components: [], config: {} },
  { key: 'nfs', name: 'NFS 存储', enabled: true, available: true, status: 'installed', components: [],
    config: { exports_mode: 'managed', server_address: '10.0.0.1', share_path: '/srv/nfs', worker_mount_path: '/srv/nfs', storage_class: 'nfs-storage' } },
  { key: 'prometheus', name: 'Prometheus 监控', enabled: false, available: true, status: 'not_installed', components: [], config: {} },
  { key: 'redis_sentinel', name: 'Redis 哨兵模式', enabled: false, available: true, status: 'not_installed', components: [], config: {} }
];

beforeEach(() => {
  vi.resetAllMocks();
  listNodes.mockResolvedValue([{ id: 1, hostname: 'cp-a', ip: '10.0.0.1', is_draft: false }]);
});
async function setup(overrides = {}, props = {}) {
  listComponents.mockResolvedValue({ configurationVersion: 7,
    groups: baseline.map(group => ({ ...group, ...overrides[group.key] })) });
  const wrapper = mount(KubemateComponentsView, { props: { clusterId: 42, management: true, locked: true, ...props }, global: { plugins: [ElementPlus] } });
  await flushPromises();
  return wrapper;
}
async function switchGroup(wrapper, key, enabled) { await wrapper.get(`[data-testid="group-switch-${key}"] input`).setValue(enabled); }
async function open(wrapper) {
  await wrapper.get('[data-testid="deploy-components"]').trigger('click');
  await flushPromises();
}

describe('统一组件部署确认', () => {
  it('无批量变更时仍可单独操作已安装组件', async () => {
    const wrapper = await setup();
    expect(wrapper.get('[data-testid="deploy-components"]').attributes('disabled')).toBeDefined();
    expect(wrapper.text()).toContain('暂无待执行变更');
    expect(wrapper.find('[data-testid="save-components"]').exists()).toBe(false);
    expect(wrapper.get('[data-testid="uninstall-component-traefik"]').attributes('disabled')).toBeUndefined();
    expect(wrapper.get('[data-testid="reinstall-component-traefik"]').attributes('disabled')).toBeUndefined();
    expect(wrapper.find('[data-testid="uninstall-component-kubemate"]').exists()).toBe(false);
    expect(wrapper.get('[data-testid="group-switch-traefik"] input').element.disabled).toBe(false);
  });

  it('混合清单显示三类操作，取消不保存，确认一次创建一个任务', async () => {
    const wrapper = await setup();
    await switchGroup(wrapper, 'kubemate', true);
    await switchGroup(wrapper, 'traefik', false);
    await wrapper.get('[data-testid="request-reinstall-nfs"] input').setValue(true);
    await open(wrapper);
    expect(wrapper.get('[aria-label="待部署组件"]').text()).toContain('Kubemate 管理组件');
    expect(wrapper.get('[aria-label="待卸载组件"]').text()).toContain('Traefik 网关');
    expect(wrapper.get('[aria-label="待重装组件"]').text()).toContain('NFS 存储');
    expect(deployComponents).not.toHaveBeenCalled();
    expect(updateComponents).not.toHaveBeenCalled();
    await wrapper.get('[data-testid="cancel-component-deployment"]').trigger('click');
    await open(wrapper);
    deployComponents.mockResolvedValueOnce({ job_id: 91, status: 'pending' });
    await wrapper.get('[data-testid="confirm-component-deployment"]').trigger('click');
    await flushPromises();
    expect(deployComponents).toHaveBeenCalledExactlyOnceWith(42, {
      configuration_version: 7, confirmed: true, changes: [
        { key: 'kubemate', action: 'install', expected_status: 'not_installed', enabled: true, config: {}, clear_data: false },
        { key: 'traefik', action: 'uninstall', expected_status: 'installed', enabled: false, config: {}, clear_data: false },
        { key: 'nfs', action: 'reinstall', expected_status: 'installed', enabled: true, config: baseline[2].config, clear_data: false }
      ]
    });
    expect(wrapper.emitted('job-created')[0][0]).toMatchObject({ cluster_id: 42, job_id: 91 });
    expect(wrapper.get('[data-testid="deploy-components"]').attributes('disabled')).toBeDefined();
  });

  it('修改已安装组件配置自动列为重装，关闭后不再受配置必填约束', async () => {
    const wrapper = await setup();
    await wrapper.get('[data-testid="nfs-share-path"]').setValue('/srv/new-nfs');
    await open(wrapper);
    expect(wrapper.get('[aria-label="待重装组件"]').text()).toContain('配置已修改');
    await wrapper.get('[data-testid="cancel-component-deployment"]').trigger('click');
    await wrapper.get('[data-testid="nfs-share-path"]').setValue('');
    expect(wrapper.get('[data-testid="deploy-components"]').attributes('disabled')).toBeDefined();
    await switchGroup(wrapper, 'nfs', false);
    expect(wrapper.get('[data-testid="deploy-components"]').attributes('disabled')).toBeUndefined();
  });

  it('提交中阻止重复确认、关闭和编辑', async () => {
    const wrapper = await setup();
    await switchGroup(wrapper, 'kubemate', true);
    await open(wrapper);
    let finish;
    deployComponents.mockReturnValueOnce(new Promise(resolve => { finish = resolve; }));
    await wrapper.get('[data-testid="confirm-component-deployment"]').trigger('click');
    await wrapper.get('[data-testid="confirm-component-deployment"]').trigger('click');
    expect(deployComponents).toHaveBeenCalledTimes(1);
    expect(wrapper.get('[data-testid="cancel-component-deployment"]').attributes('disabled')).toBeDefined();
    expect(wrapper.get('[data-testid="group-switch-kubemate"] input').element.disabled).toBe(true);
    finish({ job_id: 92 });
    await flushPromises();
  });

  it('单独勾选清理才提交true，失败保留确认清单并可重试', async () => {
    const wrapper = await setup();
    await switchGroup(wrapper, 'traefik', false);
    await open(wrapper);
    await wrapper.get('[data-testid="clear-component-data-traefik"] input').setValue(true);
    deployComponents.mockRejectedValueOnce(new Error('组件配置已变化，请刷新后重新确认部署'));
    await wrapper.get('[data-testid="confirm-component-deployment"]').trigger('click');
    await flushPromises();
    expect(wrapper.text()).toContain('组件配置已变化');
    expect(deployComponents.mock.calls[0][1].changes[0].clear_data).toBe(true);
    expect(wrapper.get('[data-testid="clear-component-data-traefik"] input').element.checked).toBe(true);
    deployComponents.mockResolvedValueOnce({ job_id: 93 });
    await wrapper.get('[data-testid="confirm-component-deployment"]').trigger('click');
    await flushPromises();
    expect(wrapper.emitted('job-created')[0][0].job_id).toBe(93);
  });

  it('重新打开确认会重置清理选项，NFS和Prometheus继续禁止清理', async () => {
    const wrapper = await setup({ prometheus: { enabled: true, status: 'installed' } });
    for (const key of ['traefik', 'nfs', 'prometheus']) await switchGroup(wrapper, key, false);
    await open(wrapper);
    await wrapper.get('[data-testid="clear-component-data-traefik"] input').setValue(true);
    await wrapper.get('[data-testid="cancel-component-deployment"]').trigger('click');
    await open(wrapper);
    expect(wrapper.get('[data-testid="clear-component-data-traefik"] input').element.checked).toBe(false);
    expect(wrapper.get('[data-testid="clear-component-data-nfs"] input').element.disabled).toBe(true);
    expect(wrapper.get('[data-testid="clear-component-data-prometheus"] input').element.disabled).toBe(true);
    deployComponents.mockResolvedValueOnce({ job_id: 94 });
    wrapper.findComponent(ComponentDeploymentDialog).vm.$emit('confirm', { nfs: true, prometheus: true });
    await flushPromises();
    expect(deployComponents.mock.calls[0][1].changes.every(item => !item.clear_data)).toBe(true);
  });

  it('已安装Redis密码保持只读，重装请求不携带空密码', async () => {
    const wrapper = await setup({ redis_sentinel: { enabled: true, status: 'installed', config: { has_password: true } } });
    expect(wrapper.get('[data-testid="redis-password"]').element.disabled).toBe(true);
    await wrapper.get('[data-testid="request-reinstall-redis_sentinel"] input').setValue(true);
    await open(wrapper);
    deployComponents.mockResolvedValueOnce({ job_id: 95 });
    await wrapper.get('[data-testid="confirm-component-deployment"]').trigger('click');
    await flushPromises();
    expect(deployComponents.mock.calls[0][1].changes[0].config).toEqual({ has_password: true });
  });

  it('确认期间出现集群活动任务时禁止提交', async () => {
    const wrapper = await setup();
    await switchGroup(wrapper, 'traefik', false);
    await open(wrapper);
    await wrapper.setProps({ busy: true });
    expect(wrapper.get('[data-testid="confirm-component-deployment"]').attributes('disabled')).toBeDefined();
    wrapper.findComponent(ComponentDeploymentDialog).vm.$emit('confirm', {});
    expect(deployComponents).not.toHaveBeenCalled();
  });

  it('已保存配置但重装未执行时，重新加载后仍列为待重装', async () => {
    const wrapper = await setup({ traefik: { enabled: true, status: 'failed' } });
    expect(wrapper.get('[data-testid="deploy-components"]').attributes('disabled')).toBeUndefined();
    expect(wrapper.text()).not.toContain('暂无待执行变更');
    await open(wrapper);
    expect(wrapper.get('[aria-label="待重装组件"]').text()).toContain('Traefik 网关');
    deployComponents.mockResolvedValueOnce({ job_id: 97 });
    await wrapper.get('[data-testid="confirm-component-deployment"]').trigger('click');
    await flushPromises();
    expect(deployComponents.mock.calls[0][1].changes[0]).toMatchObject({
      key: 'traefik', action: 'reinstall', expected_status: 'failed', enabled: true
    });
  });

  it.each(['resolve', 'reject'])('切换集群后忽略旧任务%s响应', async result => {
    const wrapper = await setup();
    await switchGroup(wrapper, 'traefik', false);
    await open(wrapper);
    let resolveOld, rejectOld;
    deployComponents.mockReturnValueOnce(new Promise((resolve, reject) => { resolveOld = resolve; rejectOld = reject; }));
    await wrapper.get('[data-testid="confirm-component-deployment"]').trigger('click');
    listComponents.mockResolvedValueOnce({ configurationVersion: 8, groups: [{ ...baseline[0], name: '新集群组件' }] });
    await wrapper.setProps({ clusterId: 43 });
    await flushPromises();
    if (result === 'resolve') resolveOld({ job_id: 96 });
    else rejectOld(new Error('旧集群创建失败'));
    await flushPromises();
    expect(wrapper.text()).toContain('新集群组件');
    expect(wrapper.text()).not.toContain('旧集群创建失败');
    expect(wrapper.emitted('job-created')).toBeUndefined();
  });

  it.each(['installing', 'uninstalling', 'reinstalling'])('%s组件不可修改', async status => {
    const wrapper = await setup({ traefik: { status } });
    expect(wrapper.get('[data-testid="group-switch-traefik"] input').element.disabled).toBe(true);
    expect(wrapper.get('[data-testid="deploy-components"]').attributes('disabled')).toBeDefined();
  });
});

describe('单组件生命周期操作', () => {
  it('卸载仅提交目标组件并保留数据和已保存配置', async () => {
    const wrapper = await setup();
    await wrapper.get('[data-testid="nfs-share-path"]').setValue('');
    await switchGroup(wrapper, 'kubemate', true);
    await wrapper.get('[data-testid="uninstall-component-nfs"]').trigger('click');
    await flushPromises();
    expect(wrapper.get('[aria-label="待卸载组件"]').text()).toContain('NFS 存储');
    expect(wrapper.find('[aria-label="待部署组件"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="clear-component-data-nfs"]').exists()).toBe(false);
    await wrapper.get('[data-testid="cancel-component-deployment"]').trigger('click');
    expect(deployComponents).not.toHaveBeenCalled();
    expect(wrapper.get('[data-testid="nfs-share-path"]').element.value).toBe('');

    await wrapper.get('[data-testid="uninstall-component-nfs"]').trigger('click');
    deployComponents.mockResolvedValueOnce({ job_id: 101 });
    await wrapper.get('[data-testid="confirm-component-deployment"]').trigger('click');
    await flushPromises();
    expect(deployComponents).toHaveBeenCalledExactlyOnceWith(42, {
      configuration_version: 7, confirmed: true,
      changes: [{ key: 'nfs', action: 'uninstall', expected_status: 'installed', enabled: false, config: null, clear_data: false }]
    });
    expect(updateComponents).not.toHaveBeenCalled();
    expect(wrapper.emitted('job-created')[0][0]).toMatchObject({ job_id: 101, preserve_drafts: true });

    listComponents.mockResolvedValueOnce({ configurationVersion: 8, groups: baseline.map(group =>
      group.key === 'nfs' ? { ...group, enabled: false, status: 'not_installed' } : group) });
    await wrapper.setProps({ refreshVersion: 1 });
    await flushPromises();
    expect(wrapper.get('[data-testid="group-switch-kubemate"] input').element.checked).toBe(true);
    expect(wrapper.get('[data-testid="group-switch-nfs"] input').element.checked).toBe(false);
    expect(wrapper.find('[data-testid="uninstall-component-nfs"]').exists()).toBe(false);
    expect(wrapper.get('[data-testid="deploy-components"]').text()).toContain('1 项变更');
    await open(wrapper);
    deployComponents.mockResolvedValueOnce({ job_id: 102 });
    await wrapper.get('[data-testid="confirm-component-deployment"]').trigger('click');
    expect(deployComponents.mock.lastCall[1].configuration_version).toBe(8);
  });

  it('重装只校验并应用目标配置，单项请求始终保留数据', async () => {
    const wrapper = await setup();
    await switchGroup(wrapper, 'redis_sentinel', true);
    await wrapper.get('[data-testid="nfs-share-path"]').setValue('');
    expect(wrapper.get('[data-testid="reinstall-component-nfs"]').attributes('disabled')).toBeDefined();
    await wrapper.get('[data-testid="nfs-share-path"]').setValue('/srv/updated-nfs');
    expect(wrapper.get('[data-testid="deploy-components"]').attributes('disabled')).toBeDefined();
    await wrapper.get('[data-testid="reinstall-component-nfs"]').trigger('click');
    await flushPromises();
    expect(wrapper.get('[aria-label="待重装组件"]').text()).toContain('配置已修改');
    expect(wrapper.find('[aria-label="待卸载组件"]').exists()).toBe(false);
    deployComponents.mockResolvedValueOnce({ job_id: 103 });
    wrapper.findComponent(ComponentDeploymentDialog).vm.$emit('confirm', { nfs: true });
    await flushPromises();
    expect(deployComponents.mock.lastCall[1].changes).toEqual([
      { key: 'nfs', action: 'reinstall', expected_status: 'installed', enabled: true,
        config: { ...baseline[2].config, share_path: '/srv/updated-nfs' }, clear_data: false }
    ]);
  });

  it('执行失败仍可重试，遇到 409 须刷新后重新确认', async () => {
    const wrapper = await setup({ traefik: { status: 'failed', enabled: false } });
    await wrapper.get('[data-testid="reinstall-component-traefik"]').trigger('click');
    deployComponents.mockRejectedValueOnce(Object.assign(new Error('组件状态已变化'), { status: 409 }));
    expect(wrapper.find('[data-testid="clear-component-data-traefik"]').exists()).toBe(false);
    wrapper.findComponent(ComponentDeploymentDialog).vm.$emit('confirm', { traefik: true });
    await flushPromises();
    expect(deployComponents.mock.lastCall[1].changes[0]).toMatchObject({ key: 'traefik', expected_status: 'failed', enabled: true, clear_data: false });
    expect(wrapper.text()).toContain('请取消并刷新页面后重新确认');
    expect(wrapper.get('[data-testid="confirm-component-deployment"]').attributes('disabled')).toBeDefined();
    await wrapper.get('[data-testid="confirm-component-deployment"]').trigger('click');
    expect(deployComponents).toHaveBeenCalledTimes(1);
  });
});
