import { mount } from '@vue/test-utils';
import { describe, expect, it } from 'vitest';
import ComponentVersionList from './ComponentVersionList.vue';

const image = (overrides = {}) => ({
  key: 'nfs:image:registry:5000/nfs-subdir-external-provisioner:v4.0.2',
  component: 'nfs', name: 'nfs-subdir-external-provisioner', version: 'v4.0.2',
  kind: 'image', reference: 'registry:5000/nfs-subdir-external-provisioner:v4.0.2', source: 'values.yaml',
  ...overrides
});

describe('计划安装组件版本清单', () => {
  it('合并同一组件的 Chart、镜像及仓库来源，保留 Chart 信息', () => {
    const versions = [
      image(),
      image({ key: 'nfs:chart', kind: 'helm', version: '4.0.2', reference: 'nfs-subdir-external-provisioner-4.0.18', source: 'Chart.yaml' }),
      image({ key: 'nfs:public', reference: 'registry.k8s.io/sig-storage/nfs-subdir-external-provisioner:v4.0.2' })
    ];
    const original = structuredClone(versions);
    const wrapper = mount(ComponentVersionList, { props: { versions } });

    expect(wrapper.findAll('li')).toHaveLength(1);
    expect(wrapper.get('.version-number').text()).toBe('v4.0.2');
    expect(wrapper.text()).toContain('Chart：nfs-subdir-external-provisioner-4.0.18');
    expect(versions).toEqual(original);
  });

  it('统一大小写及空格、下划线命名，合并产品声明与镜像', () => {
    const wrapper = mount(ComponentVersionList, { props: { versions: [
      image({ component: 'prometheus', name: 'Prometheus', kind: 'operator', version: 'v2.55.1' }),
      image({ key: 'prometheus:image', component: 'prometheus', name: 'prometheus', version: '2.55.1' }),
      image({ key: 'metrics:a', name: ' Metrics_Server ', version: '0.7.1' }),
      image({ key: 'metrics:b', name: 'metrics server', version: 'v0.7.1' })
    ] } });

    expect(wrapper.findAll('li')).toHaveLength(2);
  });

  it('同一应用的不同 Chart 版本在一项中完整保留', () => {
    const wrapper = mount(ComponentVersionList, { props: { versions: [
      image({ kind: 'helm', reference: 'nfs-subdir-external-provisioner-4.0.17' }),
      image({ key: 'chart:new', kind: 'helm', reference: 'nfs-subdir-external-provisioner-4.0.18' })
    ] } });

    expect(wrapper.findAll('li')).toHaveLength(1);
    expect(wrapper.text()).toContain('Chart：nfs-subdir-external-provisioner-4.0.17 / nfs-subdir-external-provisioner-4.0.18');
  });

  it('同一组件的不同版本仅占一行，完整保留版本及构建后缀', () => {
    const wrapper = mount(ComponentVersionList, { props: { versions: [
      image({ name: 'redis', version: '8.10.1' }),
      image({ key: 'redis:old', name: 'redis', version: '7.4.2' }),
      image({ key: 'redis:build', name: 'redis', version: '8.10.1-debian-12-r1' })
    ] } });

    expect(wrapper.findAll('li')).toHaveLength(1);
    expect(wrapper.get('.version-number').text()).toBe('8.10.1 / 7.4.2 / 8.10.1-debian-12-r1');
  });

  it('不同组件及相似名称的独立软件保持各自记录', () => {
    const wrapper = mount(ComponentVersionList, { props: { versions: [
      image({ name: 'redis', component: 'redis_sentinel' }),
      image({ key: 'sentinel', name: 'redis-sentinel', component: 'redis_sentinel' }),
      image({ key: 'exporter', name: 'redis-exporter', component: 'redis_sentinel' }),
      image({ key: 'operator:minio', name: 'operator', component: 'minio' }),
      image({ key: 'operator:prometheus', name: 'operator', component: 'prometheus' })
    ] } });

    expect(wrapper.findAll('li')).toHaveLength(5);
  });

  it('缺少版本仍显示未知，版本数据更新后重新合并', async () => {
    const wrapper = mount(ComponentVersionList, { props: { versions: [image({ version: '' }), image({ key: 'unknown', version: null })] } });
    expect(wrapper.findAll('li')).toHaveLength(1);
    expect(wrapper.get('.version-number').text()).toBe('未知');

    await wrapper.setProps({ versions: [image({ version: '4.0.2' })] });
    expect(wrapper.get('.version-number').text()).toBe('4.0.2');
  });

  it('没有版本时保留空状态及自定义标题', () => {
    const wrapper = mount(ComponentVersionList, { props: { title: '本次确认版本' } });
    expect(wrapper.get('h2').text()).toBe('本次确认版本');
    expect(wrapper.get('[role="status"]').text()).toBe('暂无可展示的组件版本。');
    expect(wrapper.find('ul').exists()).toBe(false);
  });
});
