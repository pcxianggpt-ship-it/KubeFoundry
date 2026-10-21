import { describe, expect, it } from 'vitest';
import { mergeJobLogs } from './jobLogs';

describe('实时日志合并', () => {
  it('快照与事件使用稳定 ID 去重，相同文本的不同日志仍保留', () => {
    const snapshot = [{ id: '1:step:2:0', message: '正在安装' }];
    const live = [
      { id: '1:step:2:0', message: '正在安装' },
      { id: '1:step:2:13', message: '正在安装' }
    ];
    expect(mergeJobLogs(snapshot, live)).toHaveLength(2);
  });

  it('保留快照读取期间新到达的日志并限制显示数量', () => {
    const snapshot = Array.from({ length: 1000 }, (_, index) => ({ id: `line-${index}`, message: `日志 ${index}` }));
    const live = [{ id: 'new-line', message: '快照读取期间的新增日志' }];
    const result = mergeJobLogs(snapshot, live);
    expect(result).toHaveLength(1000);
    expect(result[0].id).toBe('line-1');
    expect(result.at(-1).message).toBe('快照读取期间的新增日志');
  });

  it('合并时继续保护敏感输出', () => {
    expect(mergeJobLogs([], [{ id: '1', message: 'password=do-not-display' }])[0].message).not.toContain('do-not-display');
  });

  it('清除终端颜色及光标序列，保留中文正文与普通方括号', () => {
    const result = mergeJobLogs([], [{ id: '1', message: '\u001b[0;32m[SUCCESS]\u001b[0m Redis 安装完成 [1,2]\u001b[K' }]);
    expect(result[0].message).toBe('[SUCCESS] Redis 安装完成 [1,2]');
    expect(mergeJobLogs([], [{ id: '2', message: '\u001b[0m' }])).toEqual([]);
  });

  it('颜色序列不能打断敏感词检查，快照和实时事件采用同一清理方式', () => {
    const snapshot = [{ id: '1', message: '\u001b[34m[INFO]\u001b[0m 开始安装' }];
    const live = [{ id: '2', message: 'pass\u001b[31mword=do-not-display' }];
    const result = mergeJobLogs(snapshot, live);
    expect(result[0].message).toBe('[INFO] 开始安装');
    expect(result[1].message).not.toContain('do-not-display');
    expect(result[1].message).toContain('敏感');
  });
});
