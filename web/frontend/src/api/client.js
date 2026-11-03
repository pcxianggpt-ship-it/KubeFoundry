import { containsSensitiveError, safeErrorMessage } from '../utils/redaction';

const JSON_HEADERS = {
  'Content-Type': 'application/json'
};

async function request(path, options = {}) {
  const response = await fetch(path, {
    ...options,
    headers: {
      ...(options.body && !(options.body instanceof FormData) ? JSON_HEADERS : {}),
      ...(options.headers || {})
    }
  });

  const text = await response.text();
  let payload = null;
  if (text) {
    try {
      payload = JSON.parse(text);
    } catch (error) {
      payload = text;
    }
  }

  if (!response.ok) {
    const rawMessage =
      payload && (payload.error || payload.message)
        ? payload.error || payload.message
        : `请求失败：${response.status}`;
    const error = new Error(safeErrorMessage({ message: rawMessage }));
    error.status = response.status;
    error.jobId = payload && payload.job_id;
    error.payload = containsSensitiveError(rawMessage) ? null : payload;
    throw error;
  }

  return payload;
}

export function listClusters() {
  return request('/api/clusters');
}

export function getCluster(clusterId) {
  return request(`/api/clusters/${clusterId}`);
}

export function createCluster(data) {
  return request('/api/clusters', {
    method: 'POST',
    body: JSON.stringify(data)
  });
}

export function updateCluster(clusterId, data) {
  return request(`/api/clusters/${clusterId}`, {
    method: 'PUT',
    body: JSON.stringify(data)
  });
}

export function resetCluster(clusterId, acknowledged, confirmationPhrase) {
  return request(`/api/clusters/${clusterId}/reset`, {
    method: 'POST',
    body: JSON.stringify({ acknowledged, confirmation_phrase: confirmationPhrase })
  });
}

export function listComponents(clusterId) { return request(`/api/clusters/${clusterId}/components`); }
export function updateComponents(clusterId, configuration) {
  return request(`/api/clusters/${clusterId}/components`, { method: 'PUT', body: JSON.stringify(configuration) });
}

export function operateComponent(clusterId, groupKey, operation, data) {
  return request(`/api/clusters/${clusterId}/components/${encodeURIComponent(groupKey)}/${operation}`, {
    method: 'POST', body: JSON.stringify(data)
  });
}

export function deployComponents(clusterId, data) {
  return request(`/api/clusters/${clusterId}/components/deploy`, { method: 'POST', body: JSON.stringify(data) });
}

export function listNodes(clusterId) {
  return request(`/api/clusters/${clusterId}/nodes`);
}

export function createNode(clusterId, data) {
  return request(`/api/clusters/${clusterId}/nodes`, {
    method: 'POST',
    body: JSON.stringify(data)
  });
}

export function updateNode(nodeId, data) {
  return request(`/api/nodes/${nodeId}`, {
    method: 'PUT',
    body: JSON.stringify(data)
  });
}

export function deleteNode(nodeId) {
  return request(`/api/nodes/${nodeId}`, {
    method: 'DELETE'
  });
}

export function copyNodes(clusterId, nodeIds) {
  return request(`/api/clusters/${clusterId}/nodes/copy`, {
    method: 'POST',
    body: JSON.stringify({ node_ids: nodeIds })
  });
}

export function getSettings() {
  return request('/api/settings');
}

export function updateSettings(data) {
  return request('/api/settings', {
    method: 'PUT',
    body: JSON.stringify(data)
  });
}

export function getClusterSettings(clusterId) {
  return request(`/api/clusters/${clusterId}/settings`);
}

export function updateClusterSettings(clusterId, data) {
  return request(`/api/clusters/${clusterId}/settings`, {
    method: 'PUT',
    body: JSON.stringify(data)
  });
}

export function startPrecheck(clusterId) {
  return request(`/api/clusters/${clusterId}/precheck`, {
    method: 'POST'
  });
}

export function startNodeTest(clusterId) {
  return request(`/api/clusters/${clusterId}/node-test`, {
    method: 'POST'
  });
}

export function getInstallPreview(clusterId) {
  return request(`/api/clusters/${clusterId}/install-preview`);
}

export function startInstall(clusterId, confirmationId, steps) {
  return request(`/api/clusters/${clusterId}/install`, {
    method: 'POST',
    body: JSON.stringify({ confirmation_id: confirmationId, steps })
  });
}

export function startComponentInstall(clusterId) {
  return request(`/api/clusters/${clusterId}/components/install`, { method: 'POST' });
}

export function listEtcdBackups(clusterId) {
  return request(`/api/clusters/${clusterId}/etcd-backups`);
}

export function listEtcdImports(clusterId) {
  return request(`/api/clusters/${clusterId}/etcd-imports`);
}

export function importEtcdSnapshot(clusterId, file, { onProgress, signal } = {}) {
  return new Promise((resolve, reject) => {
    const upload = new XMLHttpRequest();
    const body = new FormData();
    body.append('file', file);
    upload.open('POST', `/api/clusters/${clusterId}/etcd-imports`);
    upload.timeout = 30 * 60 * 1000;
    const abort = () => upload.abort();
    const cleanup = () => signal?.removeEventListener('abort', abort);
    upload.upload.onprogress = event => { if (event.lengthComputable) onProgress?.(Math.round(event.loaded / event.total * 100)); };
    upload.onload = () => {
      cleanup();
      let payload;
      try { payload = JSON.parse(upload.responseText); } catch (failure) { payload = {}; }
      if (upload.status >= 200 && upload.status < 300) resolve(payload);
      else {
        const error = new Error(safeErrorMessage({ message: payload.message || '快照上传失败，请稍后重试' }));
        error.status = upload.status; reject(error);
      }
    };
    upload.onerror = () => { cleanup(); reject(new Error('快照上传连接中断，请检查导入记录后重试')); };
    upload.ontimeout = () => { cleanup(); reject(new Error('快照上传超时，请检查导入记录后重试')); };
    upload.onabort = () => { cleanup(); reject(new DOMException('上传已取消', 'AbortError')); };
    if (signal?.aborted) { reject(new DOMException('上传已取消', 'AbortError')); return; }
    signal?.addEventListener('abort', abort, { once: true });
    upload.send(body);
  });
}

export function restoreCluster(clusterId, data) {
  return request(`/api/clusters/${clusterId}/restore`, { method: 'POST', body: JSON.stringify(data) });
}

export function listJobs(clusterId = null) {
  const query = clusterId ? `?cluster_id=${clusterId}` : '';
  return request(`/api/jobs${query}`);
}

export function getInstallPlan(clusterId) {
  return request(`/api/clusters/${clusterId}/install-plan`);
}

export function getJob(jobId) {
  return request(`/api/jobs/${jobId}`);
}

export function getJobComponentVersions(jobId) {
  return request(`/api/jobs/${jobId}/component-versions`);
}

export function getClusterJob(clusterId, jobId) {
  return request(`/api/clusters/${clusterId}/jobs/${jobId}`);
}

export function resumeInstallJob(clusterId, jobId) {
  return request(`/api/clusters/${clusterId}/jobs/${jobId}/resume`, {
    method: 'POST'
  });
}

export function rerunInstallJob(clusterId, jobId) {
  return request(`/api/clusters/${clusterId}/jobs/${jobId}/rerun`, {
    method: 'POST'
  });
}

export function getJobSteps(jobId) {
  return request(`/api/jobs/${jobId}/steps`);
}

export function getJobLogs(jobId) {
  return request(`/api/jobs/${jobId}/logs`);
}

export function getPrecheckResults(jobId) {
  return request(`/api/jobs/${jobId}/precheck-results`);
}
