#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Rebuild dl/cmake.zip (bionic cmake + ninja + make) from Termux debs.

build-pack-525.py's cmake stage expects a zip whose root has bin/, lib/, share/
(the Termux cmake package layout). The original file was a hand-made bundle that
lived only on the author's machine, so this script regenerates it:

    python make_cmake_zip.py            # uses dl/{cmake,ninja,make}_*_aarch64.deb
"""
import io
import lzma
import re
import os
import sys
import tarfile
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
PACK = os.path.dirname(HERE)
DL = os.path.join(PACK, 'dl')
TERMUX_PREFIX = 'data/data/com.termux/files/usr/'
OUT = os.path.join(DL, 'cmake.zip')
FIXED_TIME = (2026, 11, 25, 23, 55, 12)


def ar_data(path):
    data = open(path, 'rb').read()
    assert data[:8] == b'!<arch>\n', path
    pos = 8
    while pos + 60 <= len(data):
        hdr = data[pos:pos + 60]
        name = hdr[0:16].decode().strip()
        size = int(hdr[48:58].decode().strip())
        body = data[pos + 60:pos + 60 + size]
        pos += 60 + size + (size & 1)
        if name.startswith('data.tar'):
            return lzma.decompress(body) if body[:6] == b'\xfd7zXZ\x00' else body
    raise SystemExit('no data.tar in %s' % path)


def find(pattern):
    cands = [os.path.join(DL, f) for f in os.listdir(DL) if f.startswith(pattern) and f.endswith('.deb')]
    if not cands:
        raise SystemExit('missing deb: %s*  (run: python fetch_pkgs.py termux)' % pattern)
    cands.sort()
    return cands[-1]


def norm(name):
    while name.startswith('./'):
        name = name[2:]
    return name


def collect(deb):
    files = {}      # arcname -> bytes
    links = []      # (arcname, target-relpath)
    with tarfile.open(fileobj=io.BytesIO(ar_data(deb))) as tf:
        for m in tf.getmembers():
            name = norm(m.name)
            if not name.startswith(TERMUX_PREFIX):
                continue
            rel = name[len(TERMUX_PREFIX):]
            if not rel.startswith(('bin/', 'lib/', 'share/')):
                continue
            # docs/completions are dead weight in a 344 MB pack (same trim as BUILD.md)
            if rel.startswith(('share/doc/', 'share/man/', 'share/info/', 'share/bash-completion/',
                               'share/aclocal/', 'share/emacs/', 'share/vim/')):
                continue
            if re.match(r'^share/cmake-[^/]+/(Help|Tests)/', rel):
                continue
            if m.isdir():
                continue
            if m.islnk():
                tgt = norm(m.linkname)
                tgt = tgt[len(TERMUX_PREFIX):] if tgt.startswith(TERMUX_PREFIX) else tgt
                links.append((rel, tgt))
                continue
            if m.issym():
                tgt = os.path.normpath(os.path.join(os.path.dirname(rel), m.linkname)).replace(os.sep, '/')
                links.append((rel, tgt))
                continue
            f = tf.extractfile(m)
            if f is not None:
                files[rel] = f.read()
    return files, links


def main():
    order = ['cmake_', 'ninja_', 'make_']
    merged = {}
    for pat in order:
        deb = find(pat)
        files, links = collect(deb)
        merged.update(files)
        for rel, tgt in links:
            if tgt in files:
                merged[rel] = files[tgt]
            elif tgt in merged:
                merged[rel] = merged[tgt]
            else:
                print('  !! unresolved link %s -> %s' % (rel, tgt))
        print('%-6s %-44s %d files' % (pat.rstrip('_'), os.path.basename(deb), len(files)))

    dirs = set()
    for rel in merged:
        parts = rel.split('/')[:-1]
        for i in range(1, len(parts) + 1):
            dirs.add('/'.join(parts[:i]) + '/')

    with zipfile.ZipFile(OUT, 'w', zipfile.ZIP_DEFLATED, compresslevel=9) as z:
        for d in sorted(dirs):
            zi = zipfile.ZipInfo(d, date_time=FIXED_TIME)
            zi.external_attr = ((0o40755 << 16) | 0x10)
            z.writestr(zi, b'')
        for rel in sorted(merged):
            zi = zipfile.ZipInfo(rel, date_time=FIXED_TIME)
            zi.external_attr = ((0o755 if rel.startswith(('bin/', 'libexec/')) else 0o644) << 16)
            zi.compress_type = zipfile.ZIP_DEFLATED
            z.writestr(zi, merged[rel])
    print('wrote %s  %d files  %.1f MB' % (OUT, len(merged), os.path.getsize(OUT) / 1024 ** 2))
    for key in ('bin/cmake', 'bin/ninja', 'bin/make'):
        print('  %-12s %s' % (key, 'ok' if key in merged else 'MISSING'))


if __name__ == '__main__':
    sys.exit(main())

