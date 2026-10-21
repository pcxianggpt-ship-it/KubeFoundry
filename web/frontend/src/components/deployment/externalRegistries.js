export function normalizeExternalRegistries(entries = []) {
  if (!Array.isArray(entries) || entries.length > 64) throw new Error('外部镜像仓库最多可添加 64 个');
  const seen = new Set();
  return entries.map((entry, index) => {
    const address = entry.address?.trim() || '';
    const match = address.match(/^(https?):\/\/(\[[0-9A-Fa-f:]+\]|[a-zA-Z0-9][a-zA-Z0-9.-]*)(?::([0-9]+))?$/);
    if (!match) {
      throw new Error(`第 ${index + 1} 个仓库请填写 HTTP/HTTPS 地址，不要包含路径、账号或参数`);
    }
    let url;
    try { url = new URL(address); } catch { throw new Error(`第 ${index + 1} 个仓库地址无效`); }
    if (!url.hostname || url.username || url.password || url.search || url.hash || url.pathname !== '/' || address.endsWith(':')) {
      throw new Error(`第 ${index + 1} 个仓库地址无效`);
    }
    let host = match[2].toLowerCase();
    const port = match[3] ? Number(match[3]) : null;
    if ((port !== null && (!Number.isInteger(port) || port < 1 || port > 65535)) || host.length > 253) {
      throw new Error(`第 ${index + 1} 个仓库地址无效`);
    }
    if (!host.startsWith('[')) {
      const labels = host.split('.');
      if (labels.some(label => !label || label.length > 63 || label.startsWith('-') || label.endsWith('-'))) {
        throw new Error(`第 ${index + 1} 个仓库地址无效`);
      }
      if (/^[0-9.]+$/.test(host)) {
        if (labels.length !== 4 || labels.some(label => label.length > 3 || Number(label) > 255)) throw new Error(`第 ${index + 1} 个仓库地址无效`);
        host = labels.map(label => Number(label)).join('.');
      }
    }
    const authority = `${host}${port === null ? '' : `:${port}`}`;
    const identity = authority;
    if (seen.has(identity)) throw new Error(`仓库地址重复：${authority}`);
    seen.add(identity);
    return { address: `${match[1]}://${authority}`, skip_verify: url.protocol === 'https:' && entry.skip_verify === true };
  });
}
