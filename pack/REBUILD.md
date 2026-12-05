# 从零重建 ESP-IDF 5.2.5 资源包

2026-12-05 在一台干净的 Windows 机器上完整跑通，产物 = `esp-idf-5.2.5-arm64.zip`
（368,373,979 B / 351.3 MiB / sha256 `1d7bbfad4c331c960a2a5ed25daec964f0833a64b34916b449919ad9bdd19eef`），
已在真机（MatePad BTK-W00 / Android 12）导入并对 `blink` 工程构建通过（965 个目标 / 68 s）。

需要：Windows + Python 3.11+，能访问 `mirrors.tuna.tsinghua.edu.cn`、`dl.espressif.com`、PyPI。
全流程写入 `<repo>/pack/{dl,build,staging525}`，不再依赖任何绝对路径。

## 步骤

```powershell
cd <repo>\pack

# 1) 索引 + 依赖包（debian 给 glibc，termux 给 bionic python / cmake / ninja / make）
python scripts\fetch_pkgs.py index
python scripts\fetch_pkgs.py debian
python scripts\fetch_pkgs.py termux

# 2) IDF 源码 + 两个 per-chip xtensa 工具链（带 sha256 校验、可断点续传）
python scripts\fetch_upstream.py

# 3) cmake/ninja/make 依赖的 bionic 共享库
python scripts\fetch_termux_libs.py libiconv libxml2 liblzma libcurl libexpat libjsoncpp `
    libarchive librhash libuv libandroid-spawn openssl libbz2

# 4) 由 Termux deb 重新组装 dl\cmake.zip（原来那个文件只存在于作者机器上）
python scripts\make_cmake_zip.py

# 5) 分 stage 构建（可中断续跑，锁目录 build\locks525）
foreach ($s in "idf","patch","toolchains","cmake","python","site","glibc") {
  python scripts\build-pack-525.py --stage $s
}

# 6) 校验 + 出包 + 回填 manifest + 重新生成 BUILD.md
python scripts\verify-pack-525.py
python scripts\build-pack-525.py --stage zip
python scripts\verify-pack-525.py --zip
python scripts\make-docs-525.py
```

## 相对旧流程修掉的东西

| 问题 | 处理 |
| --- | --- |
| `fetch_pkgs.py` / `fetch_termux_libs.py` 把 `dl/` `build/` 写死成 `D:\DSH\espstudio\pack` | 改成相对脚本位置 |
| 用 `curl.exe` 下载，schannel 代理环境下直接 `SEC_E_NO_CREDENTIALS` | 全部换成 `urllib`（TLS 校验放宽，构建机常见拦截代理） |
| BUILD.md 里的 curl 命令行要手敲 3 条、没有校验 | 新增 `fetch_upstream.py`：IDF + 双工具链，sha256 校验 + Range 续传 |
| `cmake.zip` 只存在于作者机器（CodePad 仓库里也没有） | 新增 `make_cmake_zip.py`：从 Termux `cmake`/`ninja`/`make` deb 重新组装 bin/ lib/ share/ |
| `CMAKE_ZIP` 写死路径 | 支持 `ESPSTUDIO_CMAKE_ZIP` 环境变量，默认 `dl/cmake.zip` |
| `stage_cmake` 假设 cmake.zip 里一定有 `lib/`（新 cmake 没有） | 复制前 `makedirs(lib, exist_ok=True)` |
| cmake 4.5.1 的 DT_NEEDED 比旧包多（libcurl/libjsoncpp/libarchive/librhash/libuv/libandroid-spawn/libcrypto/libbz2） | 由 `fetch_termux_libs.py` 补齐，verify 的 `cmake` 检查转 PASS |
| 缺失依赖按裸名字安装，装成最新版破坏 requirer 约束（esptool 要 `bitstring<5`，却装了 5.0.0） | 安装时带 requirer 给的 spec |
| esptool 4.x 只有 sdist，构建隔离环境装不上 build deps | sdist 回退加 `--no-build-isolation`（用宿主 setuptools） |
| bitstring 4.3+/5.x 依赖 `bitarray`/`tibs`（原生扩展，bionic 上不可能有） | `REQ_OVERRIDES` 钉 `bitstring<4.2` |

> 还有一个**只跟本机沙箱有关**的 workaround，没进仓库：受限 token 写不进 `tempfile.mkdtemp()`
> 建出来的 0700 目录，pip 会 `[Errno 13]`。做法是 `PYTHONPATH` 指一个 `sitecustomize.py`，
> 把 `tempfile.mkdtemp/mkstemp` 换成默认权限实现；正常机器不需要。

## 已知偏差

- `tools/cmake` 比旧包大：cmake 4.5.1 本体 + 补的 31 个 bionic 库，59.5 MiB（旧包 32.6 MiB）
- `tools/python-site` 26.3 MiB / 2173 个文件（旧包 31.1 MiB / 2345），没有 Windows 残留，
  bitstring 是 4.1.4 而不是 5.0.0
- `esp-idf` 15369 个文件（旧包 15381）：少了 `tools/unit-test-app`、`tools/test_*` 等
  被 `stage_idf` 裁掉的部分，构建无关
