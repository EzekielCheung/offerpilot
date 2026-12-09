#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
投递异常监控（会话内守护进程）。

职责：持续 tail target/logs/offerpilot.log，把<b>真正的投递异常</b>追加到
`投递异常记录.md`，供事后排查。只读日志，不动业务数据。

口径收紧（第一版误报太多，这里按日志级别 + 业务上下文双重过滤）：
  1. 只认 WARN / ERROR 级别的行；INFO 只认少数明确异常文案
     （"已达上限"、"账号已被限制"、"浏览器已关闭，正在重建"）
  2. 排除 `岗位【…】…跳过` 这类正常筛选日志 —— 它们只是碰巧含"风控""403"等词
  3. 分类基于 message 段，不基于整行（避免 jobId 里的数字误命中）

用法：
  python monitor_delivery.py            # 常驻，60s 一轮
  python monitor_delivery.py --once     # 只扫一次（增量）
  python monitor_delivery.py --full     # 全量重扫，重建报告
"""
import json
import os
import re
import sys
import time
from datetime import datetime

ROOT = os.path.dirname(os.path.abspath(__file__))
LOG = os.path.join(ROOT, 'target', 'logs', 'offerpilot.log')
OUT = os.path.join(ROOT, '投递异常记录.md')
STATE = os.path.join(ROOT, '.monitor_state.json')

# 日志级别锚点：2026-12-09T13:59:32.173+08:00  WARN 22156 --- [offerpilot] [thread] class : message
LEVEL_RE = re.compile(r'\s(INFO|WARN|ERROR)\s+\d+\s+---\s+')

# INFO 级别里值得记录的异常（其余 INFO 一律忽略）
INFO_KEYWORDS = ['已达上限', '账号已被限制', '浏览器已关闭，正在重建', '被封禁', '风控拦截']

# 业务筛选日志的特征：含"岗位【...】"且以"跳过"结尾，属于正常流程
SKIP_RE = re.compile(r'岗位【.*?】.*跳过')

# 分类规则（按顺序匹配 message 段）
RULES = [
    (r'投递失败', '投递失败', True),
    (r'TargetClosed|Target page, context or browser has been closed', '页面已关闭', True),
    (r'浏览器已关闭|页面不可用|正在重建', '浏览器异常', False),
    (r'验证页|滑块|安全验证|风控拦截', '验证/风控', True),
    (r'已达上限|今日.*上限|配额恢复', '达到日上限', True),
    (r'账号.*限制|限制访问|被封禁|403', '账号受限', True),
    (r'超时', '超时', False),
    (r'黑名单同步失败|保存.*Cookie.*失败|读取黑名单.*失败', '同步/存储失败', False),
    (r'\bERROR\b', '错误', True),
]

SEEN = set()


def read_new(full=False):
    if not os.path.exists(LOG):
        return ''
    size = os.path.getsize(LOG)
    pos = 0
    if not full and os.path.exists(STATE):
        try:
            pos = json.load(open(STATE, encoding='utf-8')).get('pos', 0)
        except Exception:
            pos = 0
    if size < pos:          # 日志被轮转 / 清空
        pos = 0
    with open(LOG, 'rb') as f:
        f.seek(pos)
        data = f.read()
    try:
        json.dump({'pos': size}, open(STATE, 'w', encoding='utf-8'))
    except Exception:
        pass
    return data.decode('utf-8', errors='replace')


def classify(line):
    """返回 (分类, 是否高优先级) 或 (None, False)。"""
    m = LEVEL_RE.search(line)
    if not m:
        return None, False
    level = m.group(1)

    # 业务筛选日志直接忽略：它们是"没投"而不是"投失败"
    if SKIP_RE.search(line):
        return None, False

    if level == 'INFO':
        if not any(k in line for k in INFO_KEYWORDS):
            return None, False
    # WARN / ERROR 全收

    # 只看 message 段（冒号后的部分），避免线程名/类名里的词误命中
    msg = line[m.end():]
    for pat, label, high in RULES:
        if re.search(pat, msg):
            return label, high
    if level in ('WARN', 'ERROR'):
        return ('警告' if level == 'WARN' else '错误'), False
    return None, False


def scan(text):
    hits = []
    for line in text.splitlines():
        line = line.strip()
        if not line or len(line) > 3000:
            continue
        label, high = classify(line)
        if not label:
            continue
        key = line[:150]
        if key in SEEN:
            continue
        SEEN.add(key)
        hits.append((label, high, line))
    return hits


def write_report(hits, rebuild=False):
    if not hits and not rebuild:
        return 0
    header = (
        '# 投递异常记录（自动采集）\n\n'
        '> 来源：`target/logs/offerpilot.log`，由 `monitor_delivery.py` 持续采集。\n'
        '> 只记录真正的投递异常（浏览器/超时/上限/验证/失败轮次），\n'
        '> 不含"岗位不匹配所以跳过"这类正常筛选行为。\n\n'
    )
    ts = datetime.now().strftime('%Y-%m-%d %H:%M:%S')
    block = [f'\n## {ts}\n']
    for label, high, line in hits:
        mark = '🔴' if high else '🟡'
        block.append(f'- {mark} **[{label}]** `{line}`')
    body = '\n'.join(block) + '\n'

    if rebuild:
        open(OUT, 'w', encoding='utf-8').write(header + body)
    else:
        if not os.path.exists(OUT):
            open(OUT, 'w', encoding='utf-8').write(header)
        open(OUT, 'a', encoding='utf-8').write(body)
    return len(hits)


def main():
    args = sys.argv[1:]
    if '--full' in args:
        text = read_new(full=True)
        hits = scan(text)
        n = write_report(hits, rebuild=True)
        print(f'[全量] 扫描 {len(text.splitlines())} 行，记录异常 {n} 条 -> {OUT}')
        return
    if '--once' in args:
        hits = scan(read_new())
        n = write_report(hits)
        print(f'[增量] 新增异常 {n} 条 -> {OUT}')
        return

    if os.path.exists(OUT):
        # 已有报告：把游标推到当前日志末尾，避免把历史再写一遍
        try:
            json.dump({'pos': os.path.getsize(LOG)}, open(STATE, 'w', encoding='utf-8'))
        except Exception:
            pass
        print('[启动] 已有报告，从当前日志末尾开始增量监控（60s/轮）')
    else:
        hits = scan(read_new(full=True))
        write_report(hits, rebuild=True)
        print(f'[启动] 历史异常 {len(hits)} 条已记录，开始增量监控（60s/轮）')
    while True:
        time.sleep(60)
        try:
            hits = scan(read_new())
            n = write_report(hits)
            if n:
                print(f'[{datetime.now().strftime("%H:%M:%S")}] 新增异常 {n} 条')
        except Exception as e:
            print(f'监控循环异常（已忽略，继续）: {e}')


if __name__ == '__main__':
    main()
