import { mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { describe, expect, it } from 'vitest';
import ClusterInfoStage from './ClusterInfoStage.vue';
import { canPreserveRegistryCredentials, createExternalRegistryDraft, normalizeExternalRegistries } from './externalRegistries';

function mountStage(cluster = {}, extra = {}) {
  return mount(ClusterInfoStage, {
    props: { cluster: { name: '生产集群', ...cluster }, ...extra },
    global: { plugins: [ElementPlus] }
  });
}

const addressInput = (wrapper, index = 0) => wrapper.get(`[data-testid="external-registry-address-${index}"]`);
const usernameInput = (wrapper, index = 0) => wrapper.get(`[data-testid="external-registry-username-${index}"]`);
const passwordInput = (wrapper, index = 0) => wrapper.get(`[data-testid="external-registry-password-${index}"]`);
const authInput = (wrapper, index = 0) => wrapper.get(`[data-testid="external-registry-auth-${index}"] input`);
const save = wrapper => wrapper.get('[data-testid="save-cluster"]').trigger('click');
const configuredRegistry = { address: 'https://secure.example:5443', auth_enabled: true, has_credentials: true };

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
      { address: 'http://another.example:5001', skip_verify: false, auth_enabled: false },
      { ...registries[1], auth_enabled: false }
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
      .toEqual([{ address: 'https://example:443', skip_verify: false, auth_enabled: false }]);
    expect(normalizeExternalRegistries([{ address: 'https://example' }, { address: 'https://example:443' }])).toHaveLength(2);
    expect(normalizeExternalRegistries([{ address: 'https://[2001:DB8::1]:5443' }]))
      .toEqual([{ address: 'https://[2001:db8::1]:5443', skip_verify: false, auth_enabled: false }]);
    expect(normalizeExternalRegistries([{ address: 'https://[2001:db8::1]' },
      { address: 'https://[2001:db8:0:0:0:0:0:1]' }])).toHaveLength(2);
  });

  it('新增需要登录的仓库，密码遮罩显示并只提交允许的字段', async () => {
    const wrapper = mountStage();
    await wrapper.get('[data-testid="add-external-registry"]').trigger('click');
    await addressInput(wrapper).setValue('https://EXAMPLE:5443');
    await authInput(wrapper).setValue(true);
    await usernameInput(wrapper).setValue('registry-user');
    const password = ' a\'"$secret:with spaces\\end ';
    await passwordInput(wrapper).setValue(password);
    expect(passwordInput(wrapper).attributes('type')).toBe('password');
    expect(passwordInput(wrapper).attributes('autocomplete')).toBe('new-password');
    expect(usernameInput(wrapper).attributes('maxlength')).toBe('256');
    expect(passwordInput(wrapper).attributes('maxlength')).toBe('1024');
    await save(wrapper);
    expect(wrapper.emitted('save')[0][0].external_registries).toEqual([{
      address: 'https://example:5443', skip_verify: false, auth_enabled: true,
      username: 'registry-user', password
    }]);
  });

  it('已有登录信息不回显，空输入保留凭据且不提交内部元数据', async () => {
    const wrapper = mountStage({ external_registries: [{
      ...configuredRegistry, username: 'server-user', password: 'server-password', credential_id: 8
    }] });
    expect(usernameInput(wrapper).element.value).toBe('');
    expect(passwordInput(wrapper).element.value).toBe('');
    expect(wrapper.text()).toContain('已配置登录信息，留空保留；更换时填写用户名和密码');
    expect(wrapper.html()).not.toContain('server-user');
    expect(wrapper.html()).not.toContain('server-password');
    await save(wrapper);
    expect(wrapper.emitted('save')[0][0].external_registries).toEqual([{
      address: configuredRegistry.address, skip_verify: false, auth_enabled: true
    }]);
  });

  it('已有登录信息可以完整替换，保存成功收到公开属性后清空明文', async () => {
    const wrapper = mountStage({ external_registries: [configuredRegistry] });
    await usernameInput(wrapper).setValue('replacement-user');
    await passwordInput(wrapper).setValue('replacement-password');
    await save(wrapper);
    expect(wrapper.emitted('save')[0][0].external_registries[0]).toMatchObject({
      username: 'replacement-user', password: 'replacement-password'
    });
    await wrapper.setProps({ cluster: { name: '生产集群', external_registries: [{ ...configuredRegistry }] } });
    expect(usernameInput(wrapper).element.value).toBe('');
    expect(passwordInput(wrapper).element.value).toBe('');
    await save(wrapper);
    expect(wrapper.emitted('save')[1][0].external_registries[0]).toEqual({
      address: configuredRegistry.address, skip_verify: false, auth_enabled: true
    });
  });

  it('关闭认证立即清除明文，重新勾选同一地址允许保留已有绑定', async () => {
    const wrapper = mountStage({ external_registries: [configuredRegistry] });
    await usernameInput(wrapper).setValue('replacement-user');
    await passwordInput(wrapper).setValue('replacement-password');
    await authInput(wrapper).setValue(false);
    expect(wrapper.find('[data-testid="external-registry-password-0"]').exists()).toBe(false);
    await save(wrapper);
    expect(wrapper.emitted('save')[0][0].external_registries).toEqual([{
      address: configuredRegistry.address, skip_verify: false, auth_enabled: false
    }]);
    await authInput(wrapper).setValue(true);
    expect(usernameInput(wrapper).element.value).toBe('');
    expect(passwordInput(wrapper).element.value).toBe('');
    await save(wrapper);
    expect(wrapper.emitted('save')[1][0].external_registries[0]).toEqual({
      address: configuredRegistry.address, skip_verify: false, auth_enabled: true
    });
  });

  it('关闭认证保存成功后，重新开启必须重新输入完整凭据', async () => {
    const wrapper = mountStage({ external_registries: [configuredRegistry] });
    await authInput(wrapper).setValue(false);
    await save(wrapper);
    await wrapper.setProps({ cluster: { name: '生产集群', external_registries: [{
      address: configuredRegistry.address, auth_enabled: false, has_credentials: false
    }] } });
    await authInput(wrapper).setValue(true);
    await save(wrapper);
    expect(wrapper.emitted('save')).toHaveLength(1);
    expect(wrapper.get('[role="alert"]').text()).toContain('同时填写用户名和密码');
  });

  it.each(['http://secure.example:5443', 'https://other.example:5443', 'https://secure.example:5444'])(
    '已有凭据在地址改为 %s 后不能沿用，填写完整新凭据后才能保存', async address => {
      const wrapper = mountStage({ external_registries: [configuredRegistry] });
      await addressInput(wrapper).setValue(address);
      expect(wrapper.text()).toContain('仓库地址已变更，请填写用户名和密码');
      await save(wrapper);
      expect(wrapper.emitted('save')).toBeUndefined();
      expect(wrapper.get('[role="alert"]').text()).toContain('同时填写用户名和密码');
      await usernameInput(wrapper).setValue('new-user');
      await passwordInput(wrapper).setValue('new-password');
      await save(wrapper);
      expect(wrapper.emitted('save')[0][0].external_registries[0]).toEqual({
        address, skip_verify: false, auth_enabled: true, username: 'new-user', password: 'new-password'
      });
    }
  );

  it('地址恢复原值或只有规范化差异时可保留凭据', async () => {
    const wrapper = mountStage({ external_registries: [configuredRegistry] });
    await addressInput(wrapper).setValue('http://secure.example:5443');
    await addressInput(wrapper).setValue('  https://SECURE.example:05443  ');
    await save(wrapper);
    expect(wrapper.emitted('save')[0][0].external_registries[0]).toEqual({
      address: configuredRegistry.address, skip_verify: false, auth_enabled: true
    });
  });

  it.each([configuredRegistry, { address: configuredRegistry.address, auth_enabled: true, has_credentials: false }])(
    '已有或尚未保存的替换输入在仓库地址改变后清空，重新输入才允许保存：%j', async registry => {
      const wrapper = mountStage({ external_registries: [registry] });
      await usernameInput(wrapper).setValue('origin-a-user');
      await passwordInput(wrapper).setValue('origin-a-password');
      await addressInput(wrapper).setValue('https://other.example:5443');
      expect(usernameInput(wrapper).element.value).toBe('');
      expect(passwordInput(wrapper).element.value).toBe('');
      await save(wrapper);
      expect(wrapper.emitted('save')).toBeUndefined();
      expect(wrapper.get('[role="alert"]').text()).toContain('同时填写用户名和密码');
      await usernameInput(wrapper).setValue('origin-b-user');
      await passwordInput(wrapper).setValue('origin-b-password');
      await save(wrapper);
      expect(wrapper.emitted('save')[0][0].external_registries[0]).toEqual({
        address: 'https://other.example:5443', skip_verify: false, auth_enabled: true,
        username: 'origin-b-user', password: 'origin-b-password'
      });
    }
  );

  it('已输入的替换凭据在仅规范化差异时保留，协议变化时清空', async () => {
    const wrapper = mountStage({ external_registries: [configuredRegistry] });
    await usernameInput(wrapper).setValue('replacement-user');
    await passwordInput(wrapper).setValue('replacement-password');
    await addressInput(wrapper).setValue('  https://SECURE.example:05443  ');
    expect(usernameInput(wrapper).element.value).toBe('replacement-user');
    expect(passwordInput(wrapper).element.value).toBe('replacement-password');
    await addressInput(wrapper).setValue('http://secure.example:5443');
    expect(usernameInput(wrapper).element.value).toBe('');
    expect(passwordInput(wrapper).element.value).toBe('');
    await save(wrapper);
    expect(wrapper.emitted('save')).toBeUndefined();
  });

  it('删除前面的仓库后，保留行继续使用自己的原始地址和稳定输入标识', async () => {
    const wrapper = mountStage({ external_registries: [
      { address: 'https://first.example', auth_enabled: true, has_credentials: true }, configuredRegistry
    ] });
    await wrapper.vm.$nextTick();
    const inputId = passwordInput(wrapper, 1).attributes('id');
    expect(inputId).toBeTruthy();
    await wrapper.get('[data-testid="remove-external-registry-0"]').trigger('click');
    expect(passwordInput(wrapper).attributes('id')).toBe(inputId);
    await save(wrapper);
    expect(wrapper.emitted('save')[0][0].external_registries[0]).toEqual({
      address: configuredRegistry.address, skip_verify: false, auth_enabled: true
    });
    await addressInput(wrapper).setValue('https://first.example');
    await save(wrapper);
    expect(wrapper.emitted('save')).toHaveLength(1);
  });

  it('删除后新增同地址仓库不会复用已删除行的凭据', async () => {
    const wrapper = mountStage({ external_registries: [configuredRegistry] });
    await wrapper.get('[data-testid="remove-external-registry-0"]').trigger('click');
    await wrapper.get('[data-testid="add-external-registry"]').trigger('click');
    await addressInput(wrapper).setValue(configuredRegistry.address);
    await authInput(wrapper).setValue(true);
    await save(wrapper);
    expect(wrapper.emitted('save')).toBeUndefined();
    expect(wrapper.get('[role="alert"]').text()).toContain('同时填写用户名和密码');
  });

  it.each([{ locked: true }, { saving: true }])('锁定或保存中禁用所有仓库输入和操作：%j', async state => {
    const wrapper = mountStage({ external_registries: [configuredRegistry] }, state);
    for (const selector of ['external-registry-address-0', 'external-registry-username-0', 'external-registry-password-0']) {
      expect(wrapper.get(`[data-testid="${selector}"]`).element.disabled).toBe(true);
    }
    expect(authInput(wrapper).element.disabled).toBe(true);
    expect(wrapper.get('[data-testid="external-registry-skip-verify-0"] input').element.disabled).toBe(true);
    for (const selector of ['add-external-registry', 'remove-external-registry-0', 'save-cluster']) {
      expect(wrapper.get(`[data-testid="${selector}"]`).attributes('disabled')).toBeDefined();
    }
    await save(wrapper);
    expect(wrapper.emitted('save')).toBeUndefined();
  });

  it('新增认证和部分替换都要求两个非空凭据', () => {
    for (const values of [{}, { username: 'user' }, { password: 'pass' },
      { username: ' ', password: 'pass' }, { username: 'user', password: '  ' },
      { username: ' ', password: ' ' }]) {
      expect(() => normalizeExternalRegistries([{
        ...createExternalRegistryDraft({ address: 'https://new.example', auth_enabled: true }), ...values
      }])).toThrow('同时填写用户名和密码');
      if (Object.keys(values).length) {
        expect(() => normalizeExternalRegistries([{
          ...createExternalRegistryDraft(configuredRegistry), ...values
        }])).toThrow('同时填写用户名和密码');
      }
    }
  });

  it('新仓库勾选认证且未输入时阻止表单提交', async () => {
    const wrapper = mountStage({ external_registries: [{ address: 'https://new.example' }] });
    await authInput(wrapper).setValue(true);
    await save(wrapper);
    expect(wrapper.emitted('save')).toBeUndefined();
    expect(wrapper.get('[role="alert"]').text()).toContain('同时填写用户名和密码');
    await usernameInput(wrapper).setValue('only-user');
    await save(wrapper);
    expect(wrapper.emitted('save')).toBeUndefined();
  });

  it.each(['\u0000', '\n', '\r', '\t', '\u007f', '\u0085', '\u009f', '\u200b', '\u2028', '\u2029'])('拒绝用户名或密码包含控制字符 %j', value => {
    for (const field of ['username', 'password']) {
      expect(() => normalizeExternalRegistries([{
        address: 'https://example', auth_enabled: true, username: 'user', password: 'pass', [field]: `a${value}b`
      }])).toThrow('不能包含控制字符');
    }
  });

  it('用户名禁止冒号，长度限制包含边界且密码允许可读特殊字符', () => {
    const entry = { address: 'https://example', auth_enabled: true, username: 'user', password: ' pass : $ \' " \\ ! ' };
    expect(normalizeExternalRegistries([entry])[0].password).toBe(entry.password);
    expect(() => normalizeExternalRegistries([{ ...entry, username: 'user:extra' }])).toThrow('用户名不能包含冒号');
    expect(normalizeExternalRegistries([{ ...entry, username: 'u'.repeat(256), password: 'p'.repeat(1024) }])).toHaveLength(1);
    expect(() => normalizeExternalRegistries([{ ...entry, username: 'u'.repeat(257) }])).toThrow('最多 256');
    expect(() => normalizeExternalRegistries([{ ...entry, password: 'p'.repeat(1025) }])).toThrow('最多 1024');
  });

  it('禁用认证忽略明文和元数据，has_credentials不能单独作为保留依据', () => {
    const draft = createExternalRegistryDraft(configuredRegistry);
    expect(normalizeExternalRegistries([{ ...draft, auth_enabled: false, username: 'unused', password: 'unused', credential_id: 9 }]))
      .toEqual([{ address: configuredRegistry.address, skip_verify: false, auth_enabled: false }]);
    expect(canPreserveRegistryCredentials(draft)).toBe(true);
    expect(canPreserveRegistryCredentials({ ...draft, original_address: '' })).toBe(false);
    expect(() => normalizeExternalRegistries([{ ...configuredRegistry }])).toThrow('同时填写用户名和密码');
    expect(() => normalizeExternalRegistries([{ ...draft, has_credentials: false }])).toThrow('同时填写用户名和密码');
  });
});
