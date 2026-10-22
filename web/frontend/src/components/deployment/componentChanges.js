export function componentAction(group, configChanged = false, reinstall = false) {
  if (!group.available || !['not_installed', 'installed', 'failed'].includes(group.status)) return '';
  if (!group.enabled) return ['installed', 'failed'].includes(group.status) ? 'uninstall' : '';
  if (group.status === 'not_installed') return 'install';
  if (group.status === 'failed' || configChanged || reinstall) return 'reinstall';
  return '';
}

export function dataClearRestriction(key) {
  return {
    nfs: 'NFS 共享目录不能清空，数据将保留。',
    prometheus: 'Prometheus 本地目录缺少独占归属记录，本期仅支持保留数据卸载或重装。'
  }[key] || '';
}

export function operationLabel(action) {
  return { install: '部署', uninstall: '卸载', reinstall: '重装' }[action] || '保持不变';
}
