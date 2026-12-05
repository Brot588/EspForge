#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Resolve packages in the local Packages indices and download the .deb files.

Portable version:
  * everything lives under <repo>/pack/{dl,build}, no absolute paths
  * downloads go through urllib (no curl.exe, no schannel); TLS verification is
    relaxed because build machines often sit behind an intercepting proxy
"""
import gzip
import os
import ssl
import sys
import json
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
PACK = os.path.dirname(HERE)
DL = os.path.join(PACK, 'dl')
os.makedirs(DL, exist_ok=True)

MIRRORS = {
    'debian': ('https://mirrors.tuna.tsinghua.edu.cn/debian/', os.path.join(DL, 'Packages.debian-bookworm.gz')),
    'termux': ('https://mirrors.tuna.tsinghua.edu.cn/termux/apt/termux-main/', os.path.join(DL, 'Packages.termux.gz')),
}

WANT = {
    'debian': ['libc6', 'libstdc++6', 'libgcc-s1', 'zlib1g'],
    'termux': ['python', 'libandroid-support', 'libandroid-posix-semaphore', 'libbz2', 'libcrypt',
               'libexpat', 'libffi', 'liblzma', 'libsqlite', 'ncurses', 'ncurses-ui-libs',
               'openssl', 'readline', 'zlib', 'gdbm', 'ca-certificates',
               'python-cryptography', 'python-psutil', 'python-cffi', 'python-pip',
               'libc++', 'zstd', 'libandroid-glob',
               # bionic cmake/ninja/make: packed into dl/cmake.zip (see make_cmake_zip.py)
               'cmake', 'ninja', 'make'],
}

CTX = ssl.create_default_context()
CTX.check_hostname = False
CTX.verify_mode = ssl.CERT_NONE


def fetch(url, out):
    if os.path.exists(out) and os.path.getsize(out) > 0:
        return 'cached'
    req = urllib.request.Request(url, headers={'User-Agent': 'packbuilder'})
    with urllib.request.urlopen(req, timeout=120, context=CTX) as r, open(out, 'wb') as f:
        while True:
            b = r.read(1 << 20)
            if not b:
                break
            f.write(b)
    return 'fetched'


def load(path):
    idx = {}
    with gzip.open(path, 'rt', encoding='utf-8', errors='replace') as f:
        cur = {}
        for line in f:
            line = line.rstrip('\n')
            if not line.strip():
                if cur.get('Package'):
                    idx.setdefault(cur['Package'], []).append(cur)
                cur = {}
                continue
            if line[0] in ' \t':
                continue
            if ':' in line:
                k, v = line.split(':', 1)
                cur.setdefault(k.strip(), v.strip())
        if cur.get('Package'):
            idx.setdefault(cur['Package'], []).append(cur)
    return idx


def main():
    repo = sys.argv[1]
    if repo == 'index':
        # refresh both apt indices first
        for name, (base, path) in MIRRORS.items():
            rel = ('dists/stable/main/binary-aarch64/Packages.gz' if name == 'termux'
                   else 'dists/bookworm/main/binary-arm64/Packages.gz')
            url = base + rel
            print('index  %-8s %s -> %s' % (name, url, fetch(url, path)))
        return
    base, index = MIRRORS[repo]
    idx = load(index)
    got = []
    for name in WANT[repo]:
        if name not in idx:
            print('!! MISSING in index: %s' % name)
            continue
        p = idx[name][0]
        fn = p['Filename']
        url = base + fn
        out = os.path.join(DL, os.path.basename(fn).replace(':', '_'))
        print('%-8s %-28s %s' % (fetch(url, out), name, p['Version']))
        got.append(dict(pkg=name, version=p['Version'], file=os.path.basename(fn).replace(':', '_'),
                        size=os.path.getsize(out), url=url))
    print(json.dumps(got, indent=1))


if __name__ == '__main__':
    main()
