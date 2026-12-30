#!/usr/bin/env python3
"""把语音模型从源头拉齐、切片，产出 yaonet_im/web/asr/。

为什么要有这个脚本:模型共约 1.5GB,不进仓库(.gitignore 挡着),但 Worker 的
静态资源目录是整目录覆盖式上传——在没有 asr/ 的干净 clone 里跑 wrangler
deploy,会把线上那一份模型整个抹掉,客户端随即 404。所以部署前必须先跑这个。

源:
  TinyASR(Telegram 开源,GPL-3.0)   HF TelegramMessenger/TinyASR  models/*.tzf.gz
                                    以及 silero_vad.onnx.gz / tinypar.tpar.gz / tinylid.bin.gz
  sherpa-onnx 四套                    本仓库 Release asr-models-v1(带 bien-/zh-/en-/whisper- 前缀)

切片:超过 25MiB-1KiB 的文件按 20MiB 切,并在旁边写 <文件>.json(size/parts/sha256),
客户端 AsrDownload 先要这个 json,有就按片拉 <name>.p000/.p001...

用法:
  python3 tools/asr_build.py              # 增量:已下过的不重下
  python3 tools/asr_build.py --refresh    # 强制重下
缓存目录 /home/user/.yaonet_asr/src 在仓库外,清 /tmp 不会连带删掉。
"""
import argparse
import concurrent.futures as cf
import hashlib
import json
import os
import shutil
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.normpath(os.path.join(HERE, '..', 'web', 'asr'))
CACHE = os.environ.get('ASR_CACHE', '/home/user/.yaonet_asr/src')

HF = 'https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/'
GH = 'https://github.com/Pjjush16/yaonet_chat/releases/download/asr-models-v1/'

# 38 个语言包,与客户端 AsrModel.java 的 tiny() 一一对应
PACKS = ['zh', 'ar', 'yue', 'ta-te-kn-ml', 'ja', 'hi-mr-ur', 'gu-bn-pa-si-or-as',
         'nl-sv-no-da-is-af', 'kk-ky', 'he', 'tt-ba', 'ko', 'hu-fi-et', 'mn',
         'ka-hy', 'th-lo', 'am', 'be', 'tg', 'vi', 'bg-sr-hr-bs-sl-mk', 'tk',
         'ku', 'lt-lv', 'ro-sq', 'my', 'bn', 'fa', 'el', 'pl-cs-sk', 'uz',
         'en-ru-uk', 'id-ms', 'tr-az', 'fr-de', 'en-es-it-pt', 'en-fa', 'en-km']

SHARED = ['silero_vad.onnx.gz', 'tinypar.tpar.gz', 'tinylid.bin.gz']

# 目录 -> [(本地文件名, 远端文件名, 源)]
SHERPA = {
    'bien': [('encoder.int8.onnx', 'bien-encoder.int8.onnx', GH),
             ('decoder.onnx', 'bien-decoder.onnx', GH),
             ('joiner.int8.onnx', 'bien-joiner.int8.onnx', GH),
             ('tokens.txt', 'bien-tokens.txt', GH)],
    'zh': [('encoder.int8.onnx', 'zh-encoder.int8.onnx', GH),
           ('decoder.onnx', 'zh-decoder.onnx', GH),
           ('joiner.int8.onnx', 'zh-joiner.int8.onnx', GH),
           ('tokens.txt', 'zh-tokens.txt', GH)],
    'en': [('encoder.int8.onnx', 'en-encoder.int8.onnx', GH),
           ('decoder.onnx', 'en-decoder.onnx', GH),
           ('joiner.int8.onnx', 'en-joiner.int8.onnx', GH),
           ('tokens.txt', 'en-tokens.txt', GH)],
    'whisper': [('encoder.int8.onnx', 'whisper-encoder.int8.onnx', GH),
                ('decoder.int8.onnx', 'whisper-decoder.int8.onnx', GH),
                ('tokens.txt', 'whisper-tokens.txt', GH)],
}

SLICE = 20 * 1024 * 1024          # 单片 20MiB
LIMIT = 25 * 1024 * 1024 - 1024   # 超过就切,给 Worker 25MiB 单文件上限留余量


def jobs():
    """(本地相对路径, 远端 URL) 全表。"""
    out = []
    for p in PACKS:
        out.append((f'tiny-{p}/{p}.tzf.gz', HF + f'{p}.tzf.gz'))
    for s in SHARED:
        out.append((f'tiny-shared/{s}', HF + s))
    for d, items in SHERPA.items():
        for local, remote, base in items:
            out.append((f'{d}/{local}', base + remote))
    return out


def fetch(url, dest, refresh):
    if os.path.exists(dest) and not refresh:
        return 'cached', os.path.getsize(dest)
    os.makedirs(os.path.dirname(dest), exist_ok=True)
    tmp = dest + '.part'
    r = subprocess.run(['curl', '-fL', '--retry', '3', '--retry-delay', '2',
                        '--connect-timeout', '20', '-o', tmp, url],
                       capture_output=True)
    if r.returncode != 0:
        if os.path.exists(tmp):
            os.remove(tmp)
        raise RuntimeError(f'{url} -> {r.returncode} {r.stderr.decode()[:120]}')
    os.replace(tmp, dest)
    return 'downloaded', os.path.getsize(dest)


def stage(src, dst, refresh):
    """把缓存里的文件摆到输出目录:小于上限直接复制,否则切片并写清单。"""
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    size = os.path.getsize(src)
    if size <= LIMIT:
        shutil.copyfile(src, dst)
        for stale in os.listdir(os.path.dirname(dst)):
            if stale.startswith(os.path.basename(dst) + '.p'):
                os.remove(os.path.join(os.path.dirname(dst), stale))
        mp = dst + '.json'
        if os.path.exists(mp):
            os.remove(mp)
        return size, 1
    h = hashlib.sha256()
    parts = 0
    with open(src, 'rb') as f:
        while True:
            chunk = f.read(SLICE)
            if not chunk:
                break
            with open(f'{dst}.p{parts:03d}', 'wb') as o:
                o.write(chunk)
            h.update(chunk)
            parts += 1
    if os.path.exists(dst):
        os.remove(dst)
    with open(dst + '.json', 'w') as o:
        json.dump({'file': os.path.basename(dst), 'size': size, 'parts': parts,
                   'slice': SLICE, 'sha256': h.hexdigest()}, o)
    return size, parts


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--refresh', action='store_true', help='强制重下')
    ap.add_argument('--jobs', type=int, default=4, help='并发下载数')
    args = ap.parse_args()

    os.makedirs(CACHE, exist_ok=True)
    table = jobs()
    print(f'共 {len(table)} 个文件,缓存 {CACHE}', flush=True)
    got, fail = [], []

    def work(rel, url):
        dest = os.path.join(CACHE, rel)
        try:
            st, n = fetch(url, dest, args.refresh)
            return rel, st, n, None
        except Exception as e:
            return rel, 'fail', 0, str(e)

    with cf.ThreadPoolExecutor(max_workers=args.jobs) as ex:
        futs = [ex.submit(work, rel, url) for rel, url in table]
        for i, f in enumerate(cf.as_completed(futs), 1):
            rel, st, n, err = f.result()
            if err:
                fail.append((rel, err))
                print(f'[{i}/{len(table)}] 失败 {rel}: {err}', flush=True)
            else:
                got.append(rel)
                print(f'[{i}/{len(table)}] {st} {rel} {n/1048576:.1f}MiB', flush=True)

    if fail:
        print(f'\n{len(fail)} 个文件下载失败,未改动输出目录。', file=sys.stderr)
        for rel, err in fail[:10]:
            print(f'  {rel}: {err}', file=sys.stderr)
        return 2

    os.makedirs(OUT, exist_ok=True)
    total = 0
    nfiles = 0
    for rel, _ in table:
        size, parts = stage(os.path.join(CACHE, rel), os.path.join(OUT, rel), args.refresh)
        total += size
        nfiles += parts
    index = [{'path': rel, 'size': os.path.getsize(os.path.join(CACHE, rel))} for rel, _ in table]
    with open(os.path.join(OUT, 'index.json'), 'w') as o:
        json.dump({'total': total, 'files': index}, o, ensure_ascii=False, indent=1)
    print(f'\n完成:{len(table)} 个源文件、{nfiles} 个落地文件、{total/1048576:.0f}MiB -> {OUT}')
    return 0


if __name__ == '__main__':
    sys.exit(main())
