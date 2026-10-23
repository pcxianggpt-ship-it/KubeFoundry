let nextDraftKey = 0;
const controlCharacters = /[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]/u;

export function createExternalRegistryDraft(entry = {}) {
  return {
    address: entry.address || '',
    skip_verify: entry.skip_verify === true,
    auth_enabled: entry.auth_enabled === true,
    has_credentials: entry.has_credentials === true,
    original_address: entry.address || '',
    draft_key: `registry-${++nextDraftKey}`,
    username: '',
    password: ''
  };
}

function normalizeAddress(rawAddress, index) {
  const address = rawAddress?.trim() || '';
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
  return { address: `${match[1]}://${authority}`, authority, isHttps: url.protocol === 'https:' };
}

export function isSameRegistryAddress(first, second) {
  try {
    return normalizeAddress(first, 0).address === normalizeAddress(second, 0).address;
  } catch {
    return false;
  }
}

export function canPreserveRegistryCredentials(entry) {
  return entry.has_credentials === true && Boolean(entry.original_address) && isSameRegistryAddress(entry.address, entry.original_address);
}

export function normalizeExternalRegistries(entries = []) {
  if (!Array.isArray(entries) || entries.length > 64) throw new Error('外部镜像仓库最多可添加 64 个');
  const seen = new Set();
  return entries.map((entry, index) => {
    const { address, authority, isHttps } = normalizeAddress(entry.address, index);
    if (seen.has(authority)) throw new Error(`仓库地址重复：${authority}`);
    seen.add(authority);
    const result = { address, skip_verify: isHttps && entry.skip_verify === true, auth_enabled: entry.auth_enabled === true };
    if (!result.auth_enabled) return result;

    const username = entry.username ?? '';
    const password = entry.password ?? '';
    if (typeof username !== 'string' || typeof password !== 'string') {
      throw new Error(`第 ${index + 1} 个仓库的用户名和密码格式无效`);
    }
    if (!username && !password && canPreserveRegistryCredentials(entry)) return result;
    if (!username.trim() || !password.trim()) {
      throw new Error(`第 ${index + 1} 个仓库请同时填写用户名和密码`);
    }
    if (username.length > 256 || password.length > 1024) {
      throw new Error(`第 ${index + 1} 个仓库的用户名最多 256 个字符，密码最多 1024 个字符`);
    }
    if (controlCharacters.test(username) || controlCharacters.test(password)) {
      throw new Error(`第 ${index + 1} 个仓库的用户名和密码不能包含控制字符`);
    }
    if (username.includes(':')) throw new Error(`第 ${index + 1} 个仓库的用户名不能包含冒号`);
    return { ...result, username, password };
  });
}
