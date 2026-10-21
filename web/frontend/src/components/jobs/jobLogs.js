import { safeErrorMessage } from '../../utils/redaction';

export function mergeJobLogs(current, incoming, limit = 1000) {
  const entries = new Map();
  for (const entry of [...current, ...incoming]) {
    if (!entry?.id || !entry.message) continue;
    // 脚本日志含终端颜色等 CSI 序列，网页只展示正文；清理后再执行敏感内容检查。
    const message = String(entry.message).replace(/\u001b\[[0-?]*[ -/]*[@-~]/g, '');
    if (!message.trim()) continue;
    entries.set(String(entry.id), { ...entry, message: safeErrorMessage({ message }) });
  }
  return [...entries.values()].slice(-limit);
}
