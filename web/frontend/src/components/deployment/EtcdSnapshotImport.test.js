import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { createMemoryHistory } from 'vue-router';
import { afterEach, describe, expect, it, vi } from 'vitest';
import EtcdSnapshotImport from './EtcdSnapshotImport.vue';
import { importEtcdSnapshot, listEtcdImports, restoreCluster } from '../../api/client';
import { createAppRouter } from '../../router';
vi.mock('../../api/client', () => ({ importEtcdSnapshot: vi.fn(), listEtcdImports: vi.fn(), restoreCluster: vi.fn() }));
afterEach(() => vi.resetAllMocks());
async function setup() {
  const router = createAppRouter(createMemoryHistory());
  await router.push('/cluster-recovery/42');
  const wrapper = mount(EtcdSnapshotImport, { props: { clusterId: 42 }, global: { plugins: [ElementPlus, router] } });
  await flushPromises();
  return wrapper;
}
describe('原集群快照导入', () => {
  it('上传与校验通过后通知刷新备份，不自动创建恢复任务', async () => {
    listEtcdImports.mockResolvedValueOnce([]).mockResolvedValue([{ id: 'import-1', job_id: 101, filename: 'snapshot.db', status: 'ready', message: '导入校验通过，请单独确认恢复' }]);
    importEtcdSnapshot.mockImplementation(async (_cluster, _file, options) => { options.onProgress(100); return { id: 'import-1', job_id: 101 }; });
    const wrapper = await setup();
    const file = new File(['snapshot'], 'snapshot.db');
    Object.defineProperty(wrapper.get('input[type="file"]').element, 'files', { value: [file], configurable: true });
    await wrapper.get('input[type="file"]').trigger('change');
    await wrapper.get('[data-testid="etcd-import-submit"]').trigger('click');
    await flushPromises();
    expect(importEtcdSnapshot).toHaveBeenCalledWith('42', file, expect.objectContaining({ signal: expect.any(AbortSignal) }));
    expect(wrapper.text()).toContain('可选择恢复');
    expect(wrapper.emitted('imported')).toHaveLength(1);
    expect(restoreCluster).not.toHaveBeenCalled();
    wrapper.unmount();
  });
  it('导入失败保留原因，不能将失败记录显示成可恢复', async () => {
    listEtcdImports.mockResolvedValue([{ id: 'failed', job_id: 102, filename: 'bad.db', status: 'failed', message: '原集群身份不匹配' }]);
    const wrapper = await setup();
    expect(wrapper.text()).toContain('原集群身份不匹配');
    expect(wrapper.text()).toContain('导入失败');
    expect(wrapper.emitted('imported')).toBeUndefined();
    expect(restoreCluster).not.toHaveBeenCalled();
    wrapper.unmount();
  });
  it('首次记录加载失败后可重试，成功时清除旧错误并显示快照revision', async () => {
    listEtcdImports.mockRejectedValueOnce(new Error('导入记录加载失败')).mockResolvedValue([
      { id: 'ready', job_id: 103, filename: 'snapshot.db', status: 'ready', revision: 2751, message: '校验通过' },
    ]);
    const wrapper = await setup();
    expect(wrapper.find('[role="alert"]').exists()).toBe(true);
    await wrapper.get('[data-testid="retry-import-records"]').trigger('click');
    await flushPromises();
    expect(wrapper.find('[role="alert"]').exists()).toBe(false);
    expect(wrapper.text()).toContain('revision 2751');
    expect(wrapper.text()).toContain('可选择恢复');
    expect(listEtcdImports).toHaveBeenCalledTimes(2);
    expect(restoreCluster).not.toHaveBeenCalled();
    wrapper.unmount();
  });
});
