import { mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { describe, expect, it } from 'vitest';
import ClusterInfoStage from './ClusterInfoStage.vue';
import { normalizeExternalRegistries } from './externalRegistries';

function mountStage(cluster = {}, extra = {}) {
  return mount(ClusterInfoStage, {
    props: { cluster: { name: '生产集群', ...cluster }, ...extra },
    global: { plugins: [ElementPlus] }
  });
}

describe('外部镜像仓库', () => {
  it('在集群保存动作中提交多仓库及独立证书选项，保留上层原始数据', async () => {
    const registries = [
      { address: 'http://mirror.example:5001', skip_verify: false },
      { address: 'https://secure.example:5443', skip_verify: true }
    ];
    const wrapper = mountStage({ external_registries: registries });
    await wrapper.get('[data-testid="external-registry-address-0"]').setValue('http://another.example:5001');
    await wrapper.get('[data-testid="save-cluster"]').trigger('click');
    expect(wrapper.emitted('save')[0][0].external_registries).toEqual([
      { address: 'http://another.example:5001', skip_verify: false }, registries[1]
    ]);
    expect(registries[0].address).toBe('http://mirror.example:5001');
  });

  it('支持新增、删除、HTTP关闭证书选项和空列表保存', async () => {
    const wrapper = mountStage();
    await wrapper.get('[data-testid="add-external-registry"]').trigger('click');
    await wrapper.get('[data-testid="external-registry-address-0"]').setValue('https://mirror.example');
    const checkbox = wrapper.get('input[type="checkbox"]');
    await checkbox.setValue(true);
    await wrapper.get('[data-testid="external-registry-address-0"]').setValue('http://mirror.example');
    expect(checkbox.element.checked).toBe(false);
    expect(checkbox.element.disabled).toBe(true);
    await wrapper.get('[data-testid="remove-external-registry-0"]').trigger('click');
    await wrapper.get('[data-testid="save-cluster"]').trigger('click');
    expect(wrapper.emitted('save')[0][0].external_registries).toEqual([]);
  });

  it('无效地址显示错误并阻止提交，锁定时完整禁用', async () => {
    const wrapper = mountStage({ external_registries: [{ address: 'https://example/path', skip_verify: false }] });
    await wrapper.get('[data-testid="save-cluster"]').trigger('click');
    expect(wrapper.emitted('save')).toBeUndefined();
    expect(wrapper.get('[role="alert"]').text()).toContain('不要包含路径');
    await wrapper.setProps({ locked: true });
    expect(wrapper.get('[data-testid="external-registry-address-0"]').element.disabled).toBe(true);
    expect(wrapper.get('[data-testid="add-external-registry"]').attributes('disabled')).toBeDefined();
    expect(wrapper.get('[data-testid="remove-external-registry-0"]').attributes('disabled')).toBeDefined();
  });

  it('拒绝凭据、路径、注入、非法端口和重复仓库', () => {
    for (const address of ['https://user:pass@example', 'https://example/', 'https://example/../x',
      'https://example?token=x', 'https://example#fragment', 'https://example:65536', 'https://$(touch-x)']) {
      expect(() => normalizeExternalRegistries([{ address }])).toThrow();
    }
    expect(() => normalizeExternalRegistries([{ address: 'https://EXAMPLE' }, { address: 'http://example' }])).toThrow('重复');
    expect(normalizeExternalRegistries([{ address: 'https://EXAMPLE:443', skip_verify: false }]))
      .toEqual([{ address: 'https://example:443', skip_verify: false }]);
    expect(normalizeExternalRegistries([{ address: 'https://example' }, { address: 'https://example:443' }])).toHaveLength(2);
    expect(normalizeExternalRegistries([{ address: 'https://[2001:DB8::1]:5443' }]))
      .toEqual([{ address: 'https://[2001:db8::1]:5443', skip_verify: false }]);
    expect(normalizeExternalRegistries([{ address: 'https://[2001:db8::1]' },
      { address: 'https://[2001:db8:0:0:0:0:0:1]' }])).toHaveLength(2);
  });
});
