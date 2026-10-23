import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { createMemoryHistory } from 'vue-router';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import EtcdRestorePanel from './EtcdRestorePanel.vue';
import { createAppRouter } from '../../router';
import { listEtcdBackups, restoreCluster, listEtcdImports } from '../../api/client';
vi.mock('../../api/client', () => ({ listEtcdBackups: vi.fn(), restoreCluster: vi.fn(), listEtcdImports: vi.fn(), importEtcdSnapshot: vi.fn() }));
const backup = { node_id: 1, hostname: 'cp-1', backup_id: 'kubefactory-etcd-20261016T010000Z.db',
  created_at: '2026-10-16T01:00:00Z', revision: 42, integrity: 'verified', sha256: 'a'.repeat(64) };
async function createPanel(props = {}) {
  const router = createAppRouter(createMemoryHistory());
  await router.push('/cluster-recovery/42');
  const wrapper = mount(EtcdRestorePanel, { props: { cluster: { id: 42, name: '测试集群',
    k8s_version: '1.30.14', configuration_locked: true }, ...props },
  global: { plugins: [ElementPlus, router], stubs: { teleport: true } } });
  await flushPromises();
  return { wrapper, router };
}
describe('etcd 恢复确认', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    listEtcdImports.mockResolvedValue([]);
    listEtcdBackups.mockResolvedValue({ items: [backup], restore_supported: true });
  });
  it('只有核对备份并完成两项确认才创建恢复任务', async () => {
    restoreCluster.mockResolvedValue({ job_id: 91 });
    const { wrapper, router } = await createPanel();
    expect(wrapper.text()).toContain('保持 Kubernetes 1.30.14');
    await wrapper.get('[data-testid="select-backup-restore"]').trigger('click');
    await flushPromises();
    expect(wrapper.get('button.el-button--danger').attributes('disabled')).toBeDefined();
    await wrapper.get('.el-checkbox input').setValue(true);
    await wrapper.get('input[placeholder="RESTORE 测试集群"]').setValue('RESTORE 测试集群');
    await wrapper.get('button.el-button--danger').trigger('click');
    await flushPromises();
    expect(restoreCluster).toHaveBeenCalledExactlyOnceWith('42', { node_id: 1, backup_id: backup.backup_id,
      sha256: backup.sha256, acknowledged: true, confirmation_phrase: 'RESTORE 测试集群' });
    expect(router.currentRoute.value.fullPath).toBe('/cluster-recovery/42/jobs/91');
    wrapper.unmount();
  });
  it.each(['busy', 'invalid', 'unsupported', 'source-unverified'])('%s 时不能选择恢复', async state => {
    listEtcdBackups.mockResolvedValue({ items: [{ ...backup, integrity: state === 'invalid' ? 'invalid' : 'verified', source_validated: state !== 'source-unverified' }],
      restore_supported: state !== 'unsupported', restriction: state === 'unsupported' ? '只支持单控制面' : '' });
    const { wrapper } = await createPanel({ busy: state === 'busy' });
    expect(wrapper.get('[data-testid="select-backup-restore"]').attributes('disabled')).toBeDefined();
    expect(restoreCluster).not.toHaveBeenCalled();
    wrapper.unmount();
  });
  it('任务创建失败后保留原因，防止重复提交且允许重试', async () => {
    let reject;
    restoreCluster.mockReturnValueOnce(new Promise((resolve, rejectPromise) => { reject = rejectPromise; }));
    const { wrapper } = await createPanel();
    await wrapper.get('[data-testid="select-backup-restore"]').trigger('click');
    await flushPromises();
    await wrapper.get('.el-checkbox input').setValue(true);
    await wrapper.get('input[placeholder="RESTORE 测试集群"]').setValue('RESTORE 测试集群');
    await wrapper.get('button.el-button--danger').trigger('click');
    await wrapper.get('button.el-button--danger').trigger('click');
    expect(restoreCluster).toHaveBeenCalledTimes(1);
    reject(new Error('备份已变化，请重新读取'));
    await flushPromises();
    expect(wrapper.text()).toContain('备份已变化，请重新读取');
    expect(wrapper.get('button.el-button--danger').attributes('disabled')).toBeUndefined();
    wrapper.unmount();
  });
  it('切换集群后旧备份响应不显示为新集群备份', async () => {
    let resolveOld;
    listEtcdBackups.mockReturnValueOnce(new Promise(resolve => { resolveOld = resolve; }));
    const { wrapper } = await createPanel();
    listEtcdBackups.mockResolvedValue({ items: [], restore_supported: true });
    await wrapper.setProps({ cluster: { id: 43, name: '新集群', configuration_locked: true } });
    await flushPromises();
    resolveOld({ items: [backup], restore_supported: true });
    await flushPromises();
    expect(wrapper.text()).toContain('暂无可用的 etcd 备份记录');
    expect(wrapper.text()).not.toContain(backup.backup_id);
    wrapper.unmount();
  });

  it('控制节点扫描失败时显示原因，避免误报为没有备份', async () => {
    listEtcdBackups.mockResolvedValue({ items: [], restore_supported: true,
      errors: [{ node_id: 1, hostname: 'cp-1', message: '无法读取受管备份，请检查 SSH/root 权限' }] });
    const { wrapper } = await createPanel();
    expect(wrapper.get('[role="alert"]').text()).toContain('cp-1：无法读取受管备份');
    expect(restoreCluster).not.toHaveBeenCalled();
    wrapper.unmount();
  });
});
