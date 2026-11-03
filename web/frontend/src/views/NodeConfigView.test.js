import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { ElMessageBox } from 'element-plus';
import { beforeEach, describe, expect, it, vi } from 'vitest';

import NodeConfigView from './NodeConfigView.vue';
import { copyNodes, createNode, deleteNode, listNodes, startNodeTest, updateNode } from '../api/client';

vi.mock('../api/client', () => ({
  copyNodes: vi.fn(),
  createNode: vi.fn(),
  deleteNode: vi.fn(),
  listNodes: vi.fn(),
  startNodeTest: vi.fn(),
  updateNode: vi.fn()
}));

class FakeEventSource {
  static instances = [];
  constructor(url) {
    this.url = url;
    this.listeners = new Map();
    FakeEventSource.instances.push(this);
  }
  addEventListener(name, listener) { this.listeners.set(name, listener); }
  emit(name, payload) { this.listeners.get(name)?.({ data: JSON.stringify(payload) }); }
  close() { this.closed = true; }
}

describe('NodeConfigView', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    FakeEventSource.instances = [];
    vi.stubGlobal('EventSource', FakeEventSource);
    listNodes.mockResolvedValue({ items: [
      { id: 1, hostname: 'cp-1', ip: '10.0.0.1', roles: ['control_plane', 'registry'], ssh_user: 'root', ssh_port: 22, has_password: true, is_draft: false, node_test_status: 'pending' },
      { id: 2, hostname: 'worker-1', ip: '10.0.0.2', roles: ['worker'], ssh_user: 'root', ssh_port: 22, has_password: true, is_draft: false, node_test_status: 'failed', node_test_message: '连接超时' }
    ] });
  });

  it('节点全部测试成功且任务结束后，允许进入下一步', async () => {
    const payload = await listNodes();
    startNodeTest.mockResolvedValue({ job_id: 93, status: 'pending' });
    const wrapper = mount(NodeConfigView, {
      props: { clusterId: 42 },
      global: { plugins: [ElementPlus] }
    });
    expect(wrapper.get('[data-testid="next-components"]').attributes('disabled')).toBeDefined();
    await flushPromises();
    await wrapper.get('[data-testid="next-components"]').trigger('click');
    expect(wrapper.emitted('next')).toBeUndefined();

    await wrapper.get('[data-testid="test-all-nodes"]').trigger('click');
    await flushPromises();
    const source = FakeEventSource.instances[0];
    for (const node of payload.items) {
      source.emit('node.status', { payload: { node_id: node.id, status: 'success' } });
    }
    await wrapper.vm.$nextTick();
    expect(wrapper.get('[data-testid="next-components"]').attributes('disabled')).toBeDefined();

    listNodes.mockResolvedValue({ items: payload.items.map(node => ({ ...node, node_test_status: 'success' })) });
    source.emit('job.status', { payload: { status: 'success' } });
    await flushPromises();
    expect(wrapper.get('[data-testid="next-components"]').attributes('disabled')).toBeUndefined();
    await wrapper.get('[data-testid="next-components"]').trigger('click');
    expect(wrapper.emitted('next')).toHaveLength(1);
  });

  it('显示密码占位、中文状态并通过SSE更新节点活动', async () => {
    startNodeTest.mockResolvedValue({ job_id: 91, status: 'pending' });
    const wrapper = mount(NodeConfigView, {
      props: { clusterId: 42 },
      global: { plugins: [ElementPlus] }
    });
    await flushPromises();

    expect(wrapper.text()).toContain('密码已保存');
    expect(wrapper.text()).toContain('测试失败');
    const roleCards = wrapper.findAll('.node-role-card');
    expect(roleCards).toHaveLength(3);
    expect(roleCards.map((card) => card.text())).toEqual(['控制节点', '镜像仓库', '工作节点']);
    expect(roleCards.every(card => card.find('svg[aria-hidden="true"]').exists())).toBe(true);
    await wrapper.get('[data-testid="test-all-nodes"]').trigger('click');
    await flushPromises();
    expect(startNodeTest).toHaveBeenCalledWith(42);
    expect(FakeEventSource.instances[0].url).toBe('/api/jobs/91/events');

    FakeEventSource.instances[0].emit('node.status', {
      payload: { node_id: 2, hostname: 'worker-1', status: 'key_installing', message: '正在安装公钥' }
    });
    await wrapper.vm.$nextTick();
    expect(wrapper.text()).toContain('配置免密中');
    expect(wrapper.text()).toContain('正在安装公钥');
    FakeEventSource.instances[0].emit('node.status', {
      payload: { node_id: 2, hostname: 'worker-1', status: 'privilege_verifying', message: '正在验证 sudo 权限' }
    });
    await wrapper.vm.$nextTick();
    expect(wrapper.text()).toContain('检查执行权限中');
    expect(wrapper.text()).toContain('正在验证 sudo 权限');
  });

  it('复制节点保留密码状态，编辑后解除草稿且不发送空密码', async () => {
    copyNodes.mockResolvedValue({ items: [] });
    updateNode.mockResolvedValue({});
    const wrapper = mount(NodeConfigView, {
      props: { clusterId: 42 },
      global: { plugins: [ElementPlus] }
    });
    await flushPromises();

    await wrapper.get('[data-testid="select-node-1"] input').setValue(true);
    await wrapper.get('[data-testid="copy-selected-nodes"]').trigger('click');
    await flushPromises();
    expect(copyNodes).toHaveBeenCalledWith(42, [1]);

    await wrapper.get('[data-testid="edit-node-2"]').trigger('click');
    await wrapper.get('[data-testid="save-node"]').trigger('click');
    await flushPromises();
    expect(updateNode).toHaveBeenCalledWith(2, expect.not.objectContaining({ password: expect.anything() }));
  });

  it('失败节点提供原因和重试入口', async () => {
    startNodeTest.mockResolvedValue({ job_id: 92, status: 'pending' });
    const wrapper = mount(NodeConfigView, {
      props: { clusterId: 42 },
      global: { plugins: [ElementPlus] }
    });
    await flushPromises();

    expect(wrapper.text()).toContain('连接超时');
    expect(wrapper.find('[data-testid="show-node-config-help"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="node-sudo-help"]').exists()).toBe(false);
    expect(wrapper.get('[data-testid="retry-failed-nodes"]')).toBeTruthy();
    expect(wrapper.get('[data-testid="edit-node-2"]')).toBeTruthy();
    await wrapper.get('[data-testid="retry-failed-nodes"]').trigger('click');
    await flushPromises();
    expect(startNodeTest).toHaveBeenCalledWith(42);
  });

  it('sudo 免密校验失败时，在红色提示框内提供查看配置方法链接', async () => {
    const payload = await listNodes();
    listNodes.mockResolvedValue({ items: [
      { ...payload.items[0], ssh_user: 'app', node_test_status: 'failed', node_test_message: '远程权限校验失败：需要可非交互执行 root Bash 的免密 sudo 权限；本版本不接受 sudo 口令或需要终端交互的授权' },
      payload.items[1],
      { ...payload.items[1], id: 3, hostname: 'worker-2', ssh_user: 'deploy', node_test_message: '本版本不接受 sudo 口令或需要终端交互的授权' }
    ] });
    const wrapper = mount(NodeConfigView, {
      props: { clusterId: 42 },
      global: { plugins: [ElementPlus] }
    });
    await flushPromises();

    expect(wrapper.find('.section-actions [data-testid="show-node-config-help"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="node-sudo-help"]').exists()).toBe(false);
    const link = wrapper.get('.el-alert [data-testid="show-node-config-help"]');
    expect(link.text()).toBe('查看配置方法');
    expect(link.attributes('aria-expanded')).toBe('false');
    await link.trigger('click');
    expect(link.text()).toBe('收起配置方法');
    expect(link.attributes('aria-expanded')).toBe('true');
    const help = wrapper.get('[data-testid="node-sudo-help"]');
    const entries = help.findAll('details');
    expect(entries).toHaveLength(2);
    expect(entries[0].attributes('open')).toBeDefined();
    expect(entries[1].attributes('open')).toBeUndefined();
    expect(entries[0].text()).toContain('cp-1（10.0.0.1），SSH 用户：app');
    expect(entries[0].text()).toContain('visudo -f /etc/sudoers.d/zz-kubefactory-app');
    expect(entries[0].text()).toContain('Defaults:app !requiretty');
    expect(entries[0].text()).toContain('app ALL=(ALL:ALL) NOPASSWD: ALL');
    expect(entries[0].text()).toContain('chmod 0440 /etc/sudoers.d/zz-kubefactory-app');
    expect(entries[0].text()).toContain('chown root:root /etc/sudoers.d/zz-kubefactory-app');
    expect(entries[0].text()).toContain('visudo -c');
    expect(entries[0].text()).toContain('#includedir /etc/sudoers.d');
    expect(entries[0].text()).toContain("sudo -n -k -H -u root -- /bin/bash -p -c '/usr/bin/id -u'");
    expect(entries[1].text()).toContain('deploy ALL=(ALL:ALL) NOPASSWD: ALL');
    expect(help.text()).toContain('完整 root 权限');
    expect(help.text()).toContain('每台节点');
    expect(wrapper.get('[data-testid="retry-failed-nodes"]').exists()).toBe(true);
  });

  it('实时 sudo 错误提供查看入口，测试恢复成功后移除', async () => {
    const payload = await listNodes();
    listNodes.mockResolvedValue({ items: [
      { ...payload.items[0], ssh_user: 'app', node_test_status: 'pending' }
    ] });
    startNodeTest.mockResolvedValue({ job_id: 93, status: 'pending' });
    const wrapper = mount(NodeConfigView, {
      props: { clusterId: 42 },
      global: { plugins: [ElementPlus] }
    });
    await flushPromises();
    await wrapper.get('[data-testid="test-all-nodes"]').trigger('click');
    await flushPromises();

    const source = FakeEventSource.instances[0];
    source.emit('node.status', {
      payload: { node_id: 1, hostname: 'cp-1', status: 'failed', message: '本版本不接受 sudo 口令或需要终端交互的授权' }
    });
    await wrapper.vm.$nextTick();
    expect(wrapper.find('[data-testid="node-sudo-help"]').exists()).toBe(false);
    await wrapper.get('.el-alert [data-testid="show-node-config-help"]').trigger('click');
    expect(wrapper.get('[data-testid="node-sudo-help"]').text()).toContain('Defaults:app !requiretty');

    source.emit('node.status', { payload: { node_id: 1, status: 'privilege_verifying' } });
    await wrapper.vm.$nextTick();
    expect(wrapper.find('[data-testid="node-sudo-help"]').exists()).toBe(false);

    source.emit('node.status', { payload: { node_id: 1, status: 'success' } });
    await wrapper.vm.$nextTick();
    expect(wrapper.find('[data-testid="node-sudo-help"]').exists()).toBe(false);
  });

  it('测试前不显示独立的免密配置按钮或说明', async () => {
    const payload = await listNodes();
    listNodes.mockResolvedValue({ items: [
      { ...payload.items[0], ssh_user: 'app', node_test_status: 'pending' }
    ] });
    const wrapper = mount(NodeConfigView, {
      props: { clusterId: 42 },
      global: { plugins: [ElementPlus] }
    });
    await flushPromises();

    expect(wrapper.find('[data-testid="show-node-config-help"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="node-sudo-help"]').exists()).toBe(false);
    expect(startNodeTest).not.toHaveBeenCalled();
  });

  it('只有一个节点且写入 authorized_keys 失败时，也提供对应配置方法', async () => {
    const payload = await listNodes();
    listNodes.mockResolvedValue({ items: [
      { ...payload.items[0], hostname: 'k8sc1', ssh_user: 'app', node_test_status: 'failed', node_test_message: '节点 k8sc1 (ID: 1) 在密钥安装阶段（key_installing）失败: 写入 authorized_keys 失败，退出码: 1' }
    ] });
    const wrapper = mount(NodeConfigView, {
      props: { clusterId: 42 },
      global: { plugins: [ElementPlus] }
    });
    await flushPromises();

    expect(wrapper.findAll('.node-test-failure')).toHaveLength(1);
    const link = wrapper.get('.el-alert [data-testid="show-node-config-help"]');
    expect(link.text()).toBe('查看配置方法');
    await link.trigger('click');

    const help = wrapper.get('[data-testid="node-ssh-key-help"]');
    expect(help.text()).toContain('SSH 公钥写入配置方法');
    expect(help.text()).toContain('SSH 用户：app');
    expect(help.text()).toContain('getent passwd app');
    expect(help.text()).toContain('chmod 700 -- "$HOME/.ssh"');
    expect(help.text()).toContain('touch -- "$HOME/.ssh/authorized_keys"');
    expect(help.text()).toContain('chmod 600 -- "$HOME/.ssh/authorized_keys"');
    expect(help.text()).toContain('保留原有公钥');
    expect(help.text()).toContain('路径为符号链接或属主不符，请交管理员核对');
    expect(wrapper.find('[data-testid="node-sudo-help"]').exists()).toBe(false);
    await link.trigger('click');
    expect(wrapper.find('[data-testid="node-ssh-key-help"]').exists()).toBe(false);
  });

  it('红色提示框逐节点分行展示错误，操作链接独立显示', async () => {
    const payload = await listNodes();
    listNodes.mockResolvedValue({ items: [
      { ...payload.items[0], hostname: 'cp-1', ssh_user: 'app', node_test_status: 'failed', node_test_message: '写入 authorized_keys 失败，退出码: 1' },
      { ...payload.items[1], hostname: 'worker-1', ssh_user: 'deploy', node_test_message: '本版本不接受 sudo 口令或需要终端交互的授权' },
      { ...payload.items[1], id: 3, hostname: 'worker-2', node_test_message: '连接超时' }
    ] });
    const wrapper = mount(NodeConfigView, {
      props: { clusterId: 42 },
      global: { plugins: [ElementPlus] }
    });
    await flushPromises();

    const rows = wrapper.findAll('.el-alert .node-test-failure-list > [role="listitem"]');
    expect(rows).toHaveLength(3);
    expect(rows[0].text()).toBe('cp-1：写入 authorized_keys 失败，退出码: 1');
    expect(rows[1].text()).toBe('worker-1：本版本不接受 sudo 口令或需要终端交互的授权');
    expect(rows[2].text()).toBe('worker-2：连接超时');
    expect(wrapper.get('.node-test-alert-actions [data-testid="retry-failed-nodes"]').exists()).toBe(true);
    await wrapper.get('.node-test-alert-actions [data-testid="show-node-config-help"]').trigger('click');
    expect(wrapper.get('[data-testid="node-ssh-key-help"]').text()).toContain('SSH 用户：app');
    expect(wrapper.get('[data-testid="node-sudo-help"]').text()).toContain('SSH 用户：deploy');
  });

  it('SSH 公钥帮助不为异常用户名生成检查命令', async () => {
    const payload = await listNodes();
    listNodes.mockResolvedValue({ items: [
      { ...payload.items[0], ssh_user: 'app;id', node_test_status: 'failed', node_test_message: '写入 authorized_keys 失败，退出码: 1' }
    ] });
    const wrapper = mount(NodeConfigView, {
      props: { clusterId: 42 },
      global: { plugins: [ElementPlus] }
    });
    await flushPromises();
    await wrapper.get('.el-alert [data-testid="show-node-config-help"]').trigger('click');

    const help = wrapper.get('[data-testid="node-ssh-key-help"]');
    expect(help.text()).toContain('无法为此 SSH 用户名自动生成检查命令');
    expect(help.find('pre').exists()).toBe(false);
  });

  it('仅公钥安装阶段连接中断时，不误显示文件权限修复方法', async () => {
    const payload = await listNodes();
    listNodes.mockResolvedValue({ items: [
      { ...payload.items[0], ssh_user: 'app', node_test_status: 'failed', node_test_message: '节点 cp-1 在密钥安装阶段（key_installing）失败：SSH 连接中断' }
    ] });
    const wrapper = mount(NodeConfigView, {
      props: { clusterId: 42 },
      global: { plugins: [ElementPlus] }
    });
    await flushPromises();

    expect(wrapper.get('.node-test-failure').text()).toContain('SSH 连接中断');
    expect(wrapper.find('[data-testid="show-node-config-help"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="node-ssh-key-help"]').exists()).toBe(false);
  });

  it('识别 sudo 错误的不同措辞并仅显示需要授权的节点', async () => {
    const payload = await listNodes();
    listNodes.mockResolvedValue({ items: [
      { ...payload.items[0], node_test_status: 'failed', node_test_message: '实际 UID=0，但 root Bash 身份验证未通过' },
      { ...payload.items[1], ssh_user: 'app', node_test_message: '节点 k8sw2（privilege_verifying）失败：请配置免密sudo权限' }
    ] });
    const wrapper = mount(NodeConfigView, {
      props: { clusterId: 42 },
      global: { plugins: [ElementPlus] }
    });
    await flushPromises();

    await wrapper.get('.el-alert [data-testid="show-node-config-help"]').trigger('click');
    const help = wrapper.get('[data-testid="node-sudo-help"]');
    expect(help.findAll('details')).toHaveLength(1);
    expect(help.get('summary').text()).toContain('worker-1');
    expect(help.text()).toContain('Defaults:app !requiretty');
  });

  it('root 节点失败不显示 sudo 配置入口或额外授权规则', async () => {
    const payload = await listNodes();
    listNodes.mockResolvedValue({ items: [
      { ...payload.items[0], node_test_status: 'failed', node_test_message: '需要免密 sudo NOPASSWD 权限' }
    ] });
    const wrapper = mount(NodeConfigView, {
      props: { clusterId: 42 },
      global: { plugins: [ElementPlus] }
    });
    await flushPromises();
    expect(wrapper.find('[data-testid="node-sudo-help"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="show-node-config-help"]').exists()).toBe(false);
  });

  it('查看配置方法仅列出 sudo 失败节点，并支持收起说明', async () => {
    const payload = await listNodes();
    listNodes.mockResolvedValue({ items: [
      { ...payload.items[0], ssh_user: 'deploy', node_test_status: 'pending' },
      { ...payload.items[1], ssh_user: 'app', node_test_message: '需要免密sudo权限' }
    ] });
    const wrapper = mount(NodeConfigView, {
      props: { clusterId: 42 },
      global: { plugins: [ElementPlus] }
    });
    await flushPromises();
    expect(wrapper.find('[data-testid="node-sudo-help"]').exists()).toBe(false);

    const link = wrapper.get('.el-alert [data-testid="show-node-config-help"]');
    await link.trigger('click');
    const help = wrapper.get('[data-testid="node-sudo-help"]');
    expect(help.findAll('details')).toHaveLength(1);
    expect(help.text()).not.toContain('deploy ALL=(ALL:ALL) NOPASSWD: ALL');
    expect(help.text()).toContain('app ALL=(ALL:ALL) NOPASSWD: ALL');
    await link.trigger('click');
    expect(wrapper.find('[data-testid="node-sudo-help"]').exists()).toBe(false);
    expect(link.text()).toBe('查看配置方法');
  });

  it.each([
    { description: '换行', username: 'app\nroot ALL=(ALL) ALL' },
    { description: 'shell 元字符', username: 'app;id' },
    { description: '内置 ALL 别名', username: 'ALL' },
    { description: '大写别名', username: 'ADMINS' }
  ])('不将带有 $description 的 SSH 用户名插入配置命令', async ({ username }) => {
    const payload = await listNodes();
    listNodes.mockResolvedValue({ items: [
      { ...payload.items[0], ssh_user: username, node_test_status: 'failed', node_test_message: '本版本不接受 sudo 口令或需要终端交互的授权' }
    ] });
    const wrapper = mount(NodeConfigView, {
      props: { clusterId: 42 },
      global: { plugins: [ElementPlus] }
    });
    await flushPromises();

    await wrapper.get('.el-alert [data-testid="show-node-config-help"]').trigger('click');
    const help = wrapper.get('[data-testid="node-sudo-help"]');
    expect(help.text()).toContain('无法为此 SSH 用户名自动生成配置命令');
    expect(help.find('pre').exists()).toBe(false);
  });

  it('状态事件没有失败详情时，在任务结束刷新后提供查看配置方法入口', async () => {
    const payload = await listNodes();
    const node = { ...payload.items[0], ssh_user: 'app', node_test_status: 'pending' };
    listNodes.mockResolvedValue({ items: [node] });
    startNodeTest.mockResolvedValue({ job_id: 94, status: 'pending' });
    const wrapper = mount(NodeConfigView, {
      props: { clusterId: 42 },
      global: { plugins: [ElementPlus] }
    });
    await flushPromises();
    await wrapper.get('[data-testid="test-all-nodes"]').trigger('click');
    await flushPromises();

    const source = FakeEventSource.instances[0];
    source.emit('node.status', { payload: { node_id: 1, status: 'failed' } });
    await wrapper.vm.$nextTick();
    expect(wrapper.find('[data-testid="node-sudo-help"]').exists()).toBe(false);

    listNodes.mockResolvedValue({ items: [
      { ...node, node_test_status: 'failed', node_test_message: '节点 cp-1 在权限校验（privilege_verifying）失败：本版本不接受 sudo 口令或需要终端交互的授权' }
    ] });
    source.emit('job.status', { payload: { status: 'failed' } });
    await flushPromises();

    expect(wrapper.find('[data-testid="node-sudo-help"]').exists()).toBe(false);
    await wrapper.get('.el-alert [data-testid="show-node-config-help"]').trigger('click');
    expect(wrapper.get('[data-testid="node-sudo-help"]').text()).toContain('app ALL=(ALL:ALL) NOPASSWD: ALL');
    expect(source.closed).toBe(true);
  });

  it('新增节点并确认删除节点', async () => {
    createNode.mockResolvedValue({});
    deleteNode.mockResolvedValue();
    vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm');
    const wrapper = mount(NodeConfigView, {
      props: { clusterId: 42 },
      global: { plugins: [ElementPlus] }
    });
    await flushPromises();

    await wrapper.get('[data-testid="add-node"]').trigger('click');
    await wrapper.get('[data-testid="node-hostname"]').setValue('worker-2');
    await wrapper.get('[data-testid="node-ip"]').setValue('10.0.0.3');
    await wrapper.get('[data-testid="node-password"]').setValue('test-only-value');
    await wrapper.get('[data-testid="save-node"]').trigger('click');
    await flushPromises();
    expect(createNode).toHaveBeenCalledWith(42, expect.objectContaining({
      hostname: 'worker-2',
      ip: '10.0.0.3'
    }));

    await wrapper.get('[data-testid="delete-node-1"]').trigger('click');
    await flushPromises();
    expect(deleteNode).toHaveBeenCalledWith(1);
  });
});
