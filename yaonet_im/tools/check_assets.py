#!/usr/bin/env python3
"""部署前的静态自检：wrangler.toml 指向的 assets 目录必须存在。

存在但为空只提示不拦截——模型不进仓库，CI 里和干净 clone 里本来就是空的；
真要部署 Worker 时由 deploy.sh 自己在本地拦（文件数不足就拒绝）。
"""
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
CFG = os.path.normpath(os.path.join(HERE, '..', 'worker', 'wrangler.toml'))

cfg = open(CFG, encoding='utf-8').read()

m = re.search(r'directory\s*=\s*"([^"]+)"', cfg)
if not m:
    sys.exit('wrangler.toml 里没有 assets.directory')

assets = os.path.normpath(os.path.join(os.path.dirname(CFG), m.group(1)))
if not os.path.isdir(assets):
    sys.exit(f'assets 目录不存在：{assets}')

n = sum(len(fs) for _, _, fs in os.walk(assets))
# Worker 静态资源是整目录覆盖上传：asr/ 空着部署一次，线上 1.5GB 模型就没了。
asr = os.path.join(assets, 'asr')
na = sum(len(fs) for _, _, fs in os.walk(asr)) if os.path.isdir(asr) else 0
if na < 60:
    print(f'::warning::web/asr 只有 {na} 个文件（模型不进仓库，属正常）；'
          f'本地部署前必须先跑 asr_build.py，否则线上语音模型会被覆盖成空、客户端全部 404')

rw = re.search(r'run_worker_first\s*=\s*\[(.*?)\]', cfg, re.S)
routes = re.findall(r'"([^"]+)"', rw.group(1)) if rw else []
print(f'assets {assets}（{n} 个文件），run_worker_first {len(routes)} 条')
print('检查通过')
