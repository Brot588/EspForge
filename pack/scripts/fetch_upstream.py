#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Download the upstream archives the resource pack is built from.

Replaces the `curl.exe -L --retry 3 -C -` block in pack/BUILD.md so the build
works without curl (and behind a TLS-intercepting proxy).

  python fetch_upstream.py            # esp-idf + both toolchains
  python fetch_upstream.py --check    # only verify what is already in dl/
"""
import hashlib
import os
import ssl
import sys
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
PACK = os.path.dirname(HERE)
DL = os.path.join(PACK, 'dl')
os.makedirs(DL, exist_ok=True)

BASE_TOOLCHAIN = ('https://dl.espressif.com/github_assets/espressif/crosstool-NG/releases/download/'
                  'esp-12.2.0_20230208/')
IDF_URL = ('https://dl.espressif.com/github_assets/espressif/esp-idf/releases/download/'
           'v5.2.5/esp-idf-v5.2.5.zip')

FILES = [
    ('esp-idf-v5.2.5.zip', IDF_URL, None),
    ('xtensa-esp32-elf-12.2.0_20230208-aarch64-linux-gnu.tar.xz',
     BASE_TOOLCHAIN + 'xtensa-esp32-elf-12.2.0_20230208-aarch64-linux-gnu.tar.xz',
     '9e211a182b6ea0396a41c78f52f51d964e7875fe274ea9c81111bf0dbc90c516'),
    ('xtensa-esp32s3-elf-12.2.0_20230208-aarch64-linux-gnu.tar.xz',
     BASE_TOOLCHAIN + 'xtensa-esp32s3-elf-12.2.0_20230208-aarch64-linux-gnu.tar.xz',
     '30a1fed3ab6341feb1ae986ee55f227df6a594293ced13c65a0136eb4681087d'),
]

CTX = ssl.create_default_context()
CTX.check_hostname = False
CTX.verify_mode = ssl.CERT_NONE


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, 'rb') as f:
        for b in iter(lambda: f.read(1 << 20), b''):
            h.update(b)
    return h.hexdigest()


def download(url, out):
    tmp = out + '.part'
    req = urllib.request.Request(url, headers={'User-Agent': 'packbuilder'})
    have = os.path.getsize(tmp) if os.path.exists(tmp) else 0
    if have:
        req.add_header('Range', 'bytes=%d-' % have)
    with urllib.request.urlopen(req, timeout=120, context=CTX) as r, open(tmp, 'ab' if have else 'wb') as f:
        total = int(r.headers.get('Content-Length') or 0)
        done = have
        while True:
            b = r.read(1 << 20)
            if not b:
                break
            f.write(b)
            done += len(b)
            if total:
                sys.stdout.write('\r  %5.1f%%  %d/%d MB' % (100.0 * done / total, done >> 20, total >> 20))
                sys.stdout.flush()
    print()
    os.replace(tmp, out)


def main():
    check_only = '--check' in sys.argv
    for name, url, want in FILES:
        path = os.path.join(DL, name)
        if os.path.exists(path) and (want is None or sha256_file(path) == want):
            print('ok      %-58s %d MB' % (name, os.path.getsize(path) >> 20))
            continue
        if check_only:
            print('MISSING %s' % name)
            continue
        print('fetch   %s' % url)
        download(url, path)
        got = sha256_file(path)
        state = 'ok' if want is None or got == want else 'SHA-MISMATCH'
        print('        %s  %s  %d MB' % (state, got, os.path.getsize(path) >> 20))
        if state != 'ok':
            raise SystemExit('sha256 mismatch for %s' % name)


if __name__ == '__main__':
    main()
