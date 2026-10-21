import { afterEach, expect, it, vi } from 'vitest';
import { operateComponent } from './client';

afterEach(() => vi.unstubAllGlobals());

it.each(['install', 'uninstall', 'reinstall'])('组件 %s 提交明确确认和数据清理选项', async operation => {
  const fetch = vi.fn().mockResolvedValue({ ok: true, status: 202,
    text: async () => JSON.stringify({ job_id: 72, status: 'pending' }) });
  vi.stubGlobal('fetch', fetch);
  await expect(operateComponent(42, 'traefik', operation, { confirmation: 'traefik', clear_data: false }))
    .resolves.toEqual({ job_id: 72, status: 'pending' });
  expect(fetch).toHaveBeenCalledExactlyOnceWith(`/api/clusters/42/components/traefik/${operation}`, expect.objectContaining({
    method: 'POST', body: JSON.stringify({ confirmation: 'traefik', clear_data: false })
  }));
});

it('组件清理选项明确传给独立组件接口', async () => {
  const fetch = vi.fn().mockResolvedValue({ ok: true, status: 202,
    text: async () => JSON.stringify({ job_id: 73, status: 'pending' }) });
  vi.stubGlobal('fetch', fetch);
  await operateComponent(42, 'redis_sentinel', 'reinstall', { confirmation: 'redis_sentinel', clear_data: true });
  expect(fetch).toHaveBeenCalledExactlyOnceWith('/api/clusters/42/components/redis_sentinel/reinstall', expect.objectContaining({
    method: 'POST', body: JSON.stringify({ confirmation: 'redis_sentinel', clear_data: true })
  }));
});
