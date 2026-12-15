# EspForge — Android 平板上的 ESP32 IDE

> 官方 ESP-IDF 工程结构 + **平板本地编译** + USB 烧录 + 串口调试。
> 从 CodePad 派生；本文件同时是**交接文档**（换新会话时先读这里）。

- 工程目录：`D:\DSH\espstudio`
- 包名：`com.espforge.ide`　应用名：`EspForge`　版本：`0.1`
- 设备：HUAWEI BTK-W00（MatePad），Android 12，arm64-v8a，adb 序列号 `7VXYD24309200097`
- 最近更新：2026-11-26（**App 内完整构建跑通**、终端修好、键盘不再挡终端）

---

## 一、现在能用的 / 不能用的

| 功能 | 状态 | 说明 |
|---|---|---|
| 编辑器 / 资源管理器 / Git / 搜索 | ✅ 可用 | Monaco，顶栏搜索框 + 浮层结果 |
| 工程生成 | ✅ 可用 | 官方 IDF 结构（`CMakeLists.txt` + `main/` + `sdkconfig.defaults`） |
| 资源包导入 + 自动修补 + `.ok` 标记 | ✅ 可用 | 修补全部写进 `Toolchain`，见第四节 |
| **App 内「▶ 构建」** | ✅ **可用** | 真机从零完整构建 **66 秒 / 930 个目标**，见第六节 |
| 终端面板 | ✅ 可用 | 真 PTY，有提示符，见第五节 |
| 虚拟键盘 | ✅ 修好 | 终端里键盘不再挡住终端；编辑/搜索仍然不挤压编辑区 |
| 烧录 / 串口 | ✅ 可用（真机验证） | `serial/EspFlasher.kt` 自己实现 esptool ROM 协议；自动检测串口，烧完单次干净复位 |
| 断点调试 | ✅ 可用（真机验证） | 原生 USB-Serial/JTAG（需固件补丁，见「九·八」）与 UART 均可；硬件断点/单步/局部变量/高亮跳转 |
| 内置 Git | ✅ 可用 | `assets/git.zip`（Termux git 2.56 + 依赖闭包，见「九·九」） |
| 终端面板 | ✅ 可用 | 真 PTY，提示符显示 `~/工程名`，见第五节 |

### 已验证（真机，删掉 `build/` 和 `sdkconfig` 后从零开始）

```
App 内点 ▶：  [930/930] 构建成功 · 66s
              build/blink.bin   207,456 字节
              build/blink.elf 2,835,516 字节
CLI（run-as）：同一套资源包 + Toolchain.env() 也通过（用于对照排查）
```

![App 内构建成功](docs/espforge-build.png)

---

## 二、工具链与构建环境

构建用的工具链不在仓库里，用本机 `D:\DSH\toolchain\android` 那套
（原来是 dsh-androidforge 插件自带的，插件已卸载，工具链单独留下来了）：

```powershell
$tc = 'D:\DSH\toolchain\android'   # jdk17 / android-sdk / gradle-8.10.2
$env:JAVA_HOME="$tc\jdk17"; $env:ANDROID_HOME="$tc\android-sdk"; $env:ANDROID_SDK_ROOT=$env:ANDROID_HOME
$env:GRADLE_USER_HOME="$tc\gradle-home"; $env:ANDROID_USER_HOME="$tc\android-user"
$env:TEMP="$tc\tmp"; $env:TMP=$env:TEMP          # 必须，否则 gradle/adb 起不来
& "$tc\gradle-8.10.2\bin\gradle.bat" -p D:\DSH\espstudio assembleDebug --no-daemon --console=plain
```

产物：`app/build/outputs/apk/debug/app-debug.apk`（约 27 MB），另存 `dist\EspForge-0.1-arm64.apk`。

**adb 的坑**：adb 默认往 `%TEMP%\adb.log` 写日志，那个文件被沙箱 ACL 锁住会 `Permission denied`，
daemon 起不来。每次用 adb 前设 `$env:TEMP='D:\DSH\espstudio\.adbtmp'`。

### 原生库必须由仓库里的源码编译

| 产物 | 源码 | 编译命令（NDK r27c） |
|---|---|---|
| `app/src/main/assets/execshim` | `native/execshim.c` | `aarch64-linux-android26-clang -O2 -fPIE -pie -o ...` |
| `app/src/main/jniLibs/arm64-v8a/libptybridge.so` | `native/ptybridge.c` | `aarch64-linux-android26-clang -O2 -shared -fPIC -o ...` |
| 诊断用（不入 APK） | `native/scprobe.c`、`native/sigsysprobe.c` | 见第六节 |

```powershell
$bin='D:\DSH\toolchain\ndk\android-ndk-r27c\toolchains\llvm\prebuilt\windows-x86_64\bin'
$env:TEMP='D:\DSH\espstudio\.ntmp'               # 同理，默认 TEMP 会被 ACL 挡住
& "$bin\aarch64-linux-android26-clang.cmd" -O2 -fPIE -pie `
    -o app\src\main\assets\execshim native\execshim.c
```

**坑**：`libptybridge.so` 以前是从 CodePad 继承的，导出 `Java_com_codepad_ide_term_Pty_*`；
包名改成 `com.espforge.ide` 后 JNI 符号找不到，`Pty.start()` 静默失败、终端全黑。
改包名一定要同步重编原生库，并用 `llvm-nm -D` 确认符号名。

---

## 三、资源包（不进 APK）

`pack\esp-idf-5.2.5-arm64.zip`　**351.3 MiB**　sha256 `1d7bbfad4c331c960a2a5ed25daec964f0833a64b34916b449919ad9bdd19eef`

```
esp-idf/                  ESP-IDF v5.2.5（裁掉 .git/docs/examples）
tools/xtensa-esp32-elf/   官方 per-chip 交叉工具链 12.2.0（原始二进制，未改）
tools/xtensa-esp32s3-elf/
tools/cmake/              bionic cmake 4.5 + ninja 1.13 + make，含 api-level.h
tools/python/             bionic python 3.14.10（Termux 构建）
tools/python-site/        esptool 4.14 / kconfiglib / pyyaml / pyelftools …
glibc/                    aarch64 glibc 运行时（Debian bookworm）
manifest.json
```

设备上的位置：`/data/user/0/com.espforge.ide/files/pack`（tar 侧载的 1.2 GB 解压版）。
重建脚本在 `pack/scripts/`：`build-pack-525.py`（可续跑）、`verify-pack-525.py`、`make-docs-525.py`。

### 关键设计：glibc 工具链怎么在 bionic 上跑

工具链是 glibc 二进制，Android 是 bionic，直接 exec 会找不到 `/lib/ld-linux-aarch64.so.1`。

- **不要**对工具链二进制做 `patchelf`（会破坏 ELF 段布局，`cc1` 段错误）
- 做法：`native/execshim.c` → 原生 ELF 垫片，从 `/proc/self/exe` 向上找
  `glibc/lib/ld-linux-aarch64.so.1` 定位 pack 根，然后
  `execv(loader, [--library-path <glibc/lib> <自身>.real 原参数])`
- `Toolchain.wrapGlibc()` 把每个 ELF 可执行文件改名 `*.real`，原位置放垫片
- **必须用 ELF 垫片，不能用 shell 脚本**：ninja 用 `posix_spawn` 直接 exec，脚本形式 127

---

## 四、资源包修补（全部已落地到代码）

`Toolchain.applyPackPatches()` / `finalizePack()` 幂等执行；`PACK_VERSION` 变了老标记自动失效。
`.ok-<PACK_VERSION>`（现在是 `.ok-4`）是「资源包已就绪」的唯一标记。

| # | 修补 | 实现 | 为什么 ||---|---|---|---|
| 1 | `tools/cmake/bin/{ninja,cmake,make}` 里的 Termux shell 路径 → `/system/bin/sh`（**等长字节替换**，多余补 NUL） | `patchTermuxShell()` | Termux 版 ninja 把 shell 硬编码成 Termux 路径，每条命令 `code=127` |
| 2 | `serial/tools/list_ports_posix.py` 给 Android 加分支返回 `[]` | `patchPyserial()` | 平台未知时 pyserial 直接 `raise ImportError`，esptool 一 import 就炸 |
| 3 | `site-packages/espforge_pack.pth` 写入 `$P/tools/python-site` | `patchPythonPath()` | `idf.py` 给子进程的环境会丢 `PYTHONPATH` |
| 4 | `esp-idf/tools/cmake/gdbinit.cmake` 在 `ESP_ROM_ELF_DIR` 为空时 `return()` | `patchGdbinit()` | 包里没有 rom-elfs，`file(TO_CMAKE_PATH)` 参数不足会中断 configure |
| 5 | 工程模板 `sdkconfig.defaults` 加 `CONFIG_MBEDTLS_CERTIFICATE_BUNDLE=n` | `fs/Templates.kt` | 证书包生成要 Termux 的 `cryptography`/`_cffi_backend`，包里没有 |
| 6 | `env()` 不设 `IDF_PYTHON_ENV_PATH` | `Toolchain.env()` | 设了 IDF 会按 venv 校验依赖，走进 "venv doesn't exist" |
| 7 | glibc 的 `set_robust_list(#99)` / `rseq(#293)` 调用点 `svc #0` → `nop`；`faccessat2(#439)` → `faccessat(#48)` | `patchGlibcSyscalls()` | app seccomp 会杀这些 syscall，见第六节 |
| 8 | 垫片清掉 `GCC_EXEC_PREFIX`/`COLLECT_GCC*`，并把已包装的工具换成新垫片 | `native/execshim.c` + `refreshWrappedShims()` | 带着 `GCC_EXEC_PREFIX` 时 `cc1` 会 SIGSYS |

顺带修的：

- **`.ok` 标记**：以前只在「这次真的包了文件」时写，tar 侧载的包永远拿不到 → App 一直说「没装资源包」。
  现在统一由 `markReadyIfComplete()` 落标记，`pruneOldMarkers()` 清掉旧版本标记。
- **`refreshPack()` 里的路径写错**：原来检查 `xtensa-esp-elf-gcc`（不存在，实际 `xtensa-esp32-elf-gcc`），
  自动整理从来没触发过。现在走 `finalizePack()`，构建前也会兜一次。

---

## 五、终端与虚拟键盘（都已修）

### 终端为什么以前是黑屏

1. **WebView 调用跑到 JavaBridge 线程**：`onTerminalReady()` 由 JS 桥在子线程回调，里面直接调
   `applyTerminalSettings()` → `evaluateJavascript` 抛 "WebView method called on wrong thread"，
   整段中断，`ui { ensureTerminal() }` 从没执行。现在整个回调体都进 `ui {}`（主线程）。
2. **JNI 符号对不上**：`libptybridge.so` 还是 CodePad 的 `com.codepad.ide` 版本，
   `com.espforge.ide.term.Pty` 找不到实现 → `Pty.start()` 失败且没有任何日志。
   现在 `native/ptybridge.c` 在仓库里，失败会 `Log.e` 并把原因写进终端。

终端启动后会先打一行 `[pty fd=… pid=…]`，方便确认 PTY 真的起来了。

### 键盘：编辑/搜索「盖住」，终端「抬起来」

- 编辑器 / 搜索框获得焦点：保持 `adjustNothing`，键盘直接盖住底部面板，**不挤压编辑区**（原约定不变）。
- 终端/串口面板里的 WebView 获得焦点：把「底部面板 + 状态栏」整体**向上平移键盘高度**
  （`Modifier.offset { IntOffset(0, -dockLift) }`，`dockLift = ime.getBottom()`），只是平移、
  不改布局高度，所以终端完整露在键盘上方。

实现要点：`IdeController.dockImeFocused` 由终端/串口 WebView 的 `setOnFocusChangeListener` 维护，
编辑器拿到焦点时置 false；`Ui.kt` 里据此算 `dockLift`。

（这两处行为用文字描述即可：终端/串口拿到焦点时整块面板上移 `ime.bottom` 高度；编辑器/搜索拿到焦点时布局不动，键盘直接盖住。）

---

## 六、⚠️ 关键：怎么让 glibc 程序在 App 进程里跑起来（seccomp）

这是本项目最硬的一块。**Android app 进程的 seccomp 过滤器会 KILL_PROCESS 掉一串 syscall**，
而 glibc 的启动路径正好会用到其中几个 —— 结果是任何 glibc 二进制一 exec 就 `Bad system call`
（SIGSYS，退出码 159），连 `gcc --version` 都过不去。

### 实测的「杀名单」（`native/scprobe.c` 在 App 终端里跑出来的）

```
rseq               signal=31 (SIGSYS)
clone3             signal=31 (SIGSYS)
get_mempolicy      signal=31 (SIGSYS)
mbind              signal=31 (SIGSYS)
set_mempolicy      signal=31 (SIGSYS)
move_pages         signal=31 (SIGSYS)
migrate_pages      signal=31 (SIGSYS)
io_uring_setup     signal=31 (SIGSYS)
pkey_alloc         signal=31 (SIGSYS)
set_robust_list    signal=31 (SIGSYS)
get_robust_list    signal=31 (SIGSYS)
（process_vm_readv/writev、perf_event_open、userfaultfd、membarrier 是放行的）
```

对照：`/proc/<app pid>/status` 里 `Seccomp: 2 / Seccomp_filters: 1`；
`run-as … sh` 的 `Seccomp: 0`。这解释了为什么 CLI（`run-as`）能构建、App 里不能。

### 三处针对性处理（都在 `Toolchain` 里，随资源包就绪自动做）

1. **ld.so 与 libc.so.6 的 `set_robust_list`/`rseq`**
   glibc 每个进程启动都会调。把 `mov x8,#99` / `mov x8,#293` 后面 40 字节内的 `svc #0`
   改成 `nop`（等长替换）。ld.so 有 2 处（`0x1073c`、`0x10790`），libc 有 3 处。
   返回值 glibc 都忽略——代价只是 `PTHREAD_MUTEX_ROBUST` 的 robust 语义没了，工具链不用它。
2. **`faccessat2` → `faccessat`**
   glibc 的 `access()` 优先用 `faccessat2(#439)`，Android 杀它。把 `mov x8,#439` 直接改成
   `mov x8,#48`（老 `faccessat`，`flags=0` 时语义一致）。**ld 就是死在这一步**。
3. **`GCC_EXEC_PREFIX`**
   cc1 的环境里只要带着它就会 SIGSYS（实测：`unset` 后立刻正常）。垫片在 exec 前统一
   `unsetenv` 掉 `GCC_EXEC_PREFIX`/`COLLECT_GCC`/`COLLECT_GCC_OPTIONS`，并刷新已包装的工具。

### 以后再遇到「Bad system call」怎么定位

```powershell
# 1) 谁被杀了：先看是哪个工具
& $adb logcat -d -s EspForge        # 或看构建面板

# 2) 哪个 syscall：把探针塞进 glibc 程序（不走 shim，直接 ld.so + --preload）
$bin='D:\DSH\toolchain\ndk\android-ndk-r27c\toolchains\llvm\prebuilt\windows-x86_64\bin'
& "$bin\aarch64-linux-android26-clang.cmd" -O2 -shared -fPIC -nostdlib `
    -o cache\sigsysprobe.so native\sigsysprobe.c
# 设备上：
#   ld.so --library-path glibc/lib --preload cache/sigsysprobe.so <tool>.real ...
# 输出形如： [SIGSYS] syscall=439 addr=0x...
# 439 = faccessat2（arm64 编号见 include/uapi/asm-generic/unistd.h）

# 3) 全量探测哪些 syscall 被禁：把 native/scprobe.c 编成 aarch64 二进制，
#    在 App 内置终端里跑（它 fork 子进程逐个试，父进程报信号）
```

**注意**：`SIG_IGN` 没用（内核是 KILL_PROCESS，不是可捕获的 TRAP）；
seccomp 过滤器只能叠加不能放宽，所以只能从「别调那个 syscall」入手。

### 换目标芯片（ESP32 / ESP32-S3）

`chip` 只是一个全局选择，真正的目标记在每个工程的 `sdkconfig` 里（`CONFIG_IDF_TARGET="esp32"`）。
只把 `IDF_TARGET` 环境变量换掉会直接报错：

```
Project sdkconfig '…/sdkconfig' was generated for target 'esp32',
but environment variable IDF_TARGET is set to 'esp32s3'.
Run 'idf.py set-target esp32s3' …
```

所以 `build()` 里先比对 `sdkconfig` 的目标：不一致就先跑一次
`idf.py set-target <chip>`（IDF 会自己 fullclean、重建 sdkconfig 与 build/），再正常构建。
首次切换大约多花 60–70 秒（S3 是 971 个目标，esp32 是 930 个），之后就是增量构建。

---

## 七、构建时正确的环境变量

与 `Toolchain.env(chip)` 一致（`run-as` 下照抄就能构建）：

```sh
P=<pack 根>                       # /data/user/0/com.espforge.ide/files/pack
APP=/data/user/0/com.espforge.ide
IDF_PATH=$P/esp-idf
IDF_TOOLS_PATH=$APP/files/idf-tools
PYTHONHOME=$P/tools/python        # Termux 前缀写死，必须覆盖
PYTHONPATH=$P/tools/python-site   # 配合第 3 项 .pth 更稳
PATH=$P/tools/python/bin:$P/tools/xtensa-esp32-elf/bin:$P/tools/cmake/bin:/system/bin
LD_LIBRARY_PATH=$P/tools/python/lib:$P/tools/cmake/lib     # 只给 bionic 程序；glibc 垫片里会 unset
HOME=$APP/files/home
TMPDIR=$APP/cache/tmp
IDF_COMPONENT_MANAGER=0
IDF_PYTHON_CHECK_CONSTRAINTS=no
ESPSTUDIO_SKIP_DEP_CHECK=1        # 对应 idf_tools.py 的补丁
IDF_TARGET=esp32
PREFIX=$P/tools/cmake             # Termux 版 cmake 靠它读 include/android/api-level.h
```

**不要设 `IDF_PYTHON_ENV_PATH`**。

---

## 八、UI 约定（别改坏）

- 键盘：`windowSoftInputMode=adjustNothing`（**代码里 `MainActivity.onCreate` 也有一行，改 manifest 不够**），
  内容列**不要**加 `imePadding()`。例外只有底部面板的「平移」逻辑（见第五节），它不改变布局高度。
- 底部 Dock **永远保持挂载**：不要按 `searchOpen`/键盘把高度收 0、更不要从组合里摘掉，
  否则终端 WebView 反复 attach，点「终端」标签直接崩。
- 终端 WebView 只在「终端」页挂载（其它页挂载会盖住构建/烧录面板，`AndroidView` 是原生层压不住）。
- 顶栏（对齐 CodePad v4.7）：高度 48dp，**单行标题**（文件名 + 未保存点 + 工程名，同一行）。
  动作顺序固定：搜索 · 工程菜单(📁) · 保存（仅打开文件时出现）· 终端 · 构建/停止 · 更多。
  搜索框是顶栏内联的圆角长条（靠右贴图标，打开搜索时替换标题），
  结果用 `Popup` 浮层（左对齐、零动画、14dp 圆角），不要用 `DropdownMenu`（有入场动画会瞬间盖住输入框）。
- **工程相关动作都在工程菜单里**：工程列表、新建工程…、导入工程（zip）、导出当前工程（zip）、
  重命名当前工程…、删除当前工程…；「更多」里不要再重复这几项。
- **顶栏只放全局动作**：资源管理器(☰)、搜索、工程菜单、保存、终端、构建/停止、更多。
  烧录/串口/调试属于底部面板，不要再放回顶栏（没硬件时点了只会弹提示，看起来像坏按钮）。
  顶栏不再有「＋ 新建文件」图标（在「更多」里）。
- **底部 Dock 的动作按钮统一用 `DockAction`**：28dp 按钮 + 16dp 图标、只有图标没有文字、右对齐；
  顺序是「主操作在左、危险操作(关闭/断开/停止)在右」。
  **默认一律灰色剪影**（不传 tint），只有「正在发生 / 已激活」的状态才上色：
  构建中 = 红 ■、烧录中 = 琥珀 ⚡、串口已连接 = 红 ✕ 断开；不可用传 `enabled = false` 变暗灰。
  面板内部不要再放和头部重复的文字按钮。
- 调试页：空闲时显示崩溃回溯 / 板子信息；**开始调试**后显示 gdbstub 会话（暂停原因 · 函数 · PC、可点击的 `文件:行`、局部变量列表、断点未生效提示），Dock 图标依次是 开始调试 / 继续 / 单步跳过 / 单步进入 / 跳出 / 停止调试（顺序和灰色剪影约定不变，开始调试需已连串口且已构建出 `build/*.elf`）。
- **资源管理器顶部没有工程切换条**：工程切换只在顶栏工程菜单里（📁）。
  「更多」菜单里也不再有文件操作（新建/重命名/删除）——文件操作只在资源管理器里
  （工具条的 ＋ / 新建文件夹，或长按某一行出菜单）。
- **各面板左上角的状态标签统一用 `Muted` 灰**（构建的「ESP32 · 状态」、烧录的「未烧录」、
  串口的「未连接 USB 串口」、Git 的「⎇ 分支」），不要再用绿/红/琥珀/蓝区分。
- **终端第一行就是提示符**：不要再写 `[pty fd=… pid=…]` 之类的调试行，也不要在启动/重启时
  先塞一个 `\r\n`（会多出一行空行）。
- 文件 tab：图标放在与文字行高（14sp）等高的 Box 里居中，避免 SVG 自带留白造成「图标偏高」。
- 终端提示符是**单行** `❯ ~/projects/xxx [git分支]`（对齐 CodePad v4.7），
  不要再改回两行 `╭─ ╰─` 框线（会多出一个箭头、占两行高度）。
- 构建面板的工具栏**只放图标、不带中文文字标签**（构建/清理/自检/停止 依次为 ▶ ⟳ 🔧 ■）；
  面板第一行只剩「芯片 · 状态」文字，不要再加文字按钮。

---

## 九、代码地图

```
app/src/main/java/com/espforge/ide/
├─ IdeController.kt   状态中枢：工程/文件/构建/串口/烧录/调试/Git、终端会话
├─ Ui.kt              Compose 界面（顶栏、资源管理器、编辑器、底部 Dock、键盘平移）
├─ MainActivity.kt    WebView 创建（编辑器/终端/串口）、资源包选择器、软键盘策略
├─ run/
│   ├─ Toolchain.kt   资源包导入/整理/修补、glibc 垫片、IDF 环境变量、进程执行 ★
│   ├─ GdbClient.kt   GDB RSP 客户端（串口字节流：包帧/校验/转义/超时/停止包）
│   ├─ EspDebugger.kt 断点调试会话（Ctrl+C 进入、Z0 断点、单步/跳过/跳出、脱离）
│   ├─ ElfDebugInfo.kt addr2line / readelf / objdump 查询（行表、DWARF、反汇编缓存）
│   ├─ DebugDwarf.kt  行表 / 位置列表 / 栈帧 / DWARF info 解析（纯 Kotlin）
│   └─ DwarfInfo.kt   DWARF 变量求值与格式化
├─ serial/
│   ├─ UsbSerial.kt   UsbManager + usb-serial-for-android，DTR/RTS 复位时序
│   └─ EspFlasher.kt  esptool ROM loader 协议（SLIP / FLASH_BEGIN|DATA|END）
├─ fs/{Projects,Templates,Workspace,SearchService}.kt
└─ term/{Pty,TerminalSession}.kt
native/
├─ execshim.c         glibc 入口垫片（定位 pack、清 LD_*/GCC_*、exec ld.so）
├─ ptybridge.c        终端 PTY（forkpty+execve）→ jniLibs
├─ scprobe.c          seccomp 探测：哪些 syscall 被禁
└─ sigsysprobe.c      LD_PRELOAD 探针：抓到 SIGSYS 时打印 syscall 号
pack/scripts/         资源包构建 + 各类补丁脚本（Python 版，App 里已用 Kotlin 重写）
docs/DESIGN.md        设计说明（为什么不用 proot/patchelf/JTAG 等）
```

---

## 九·五、USB-JTAG 烧录（ESP32-S3 原生 USB）——踩过的坑

这块开发板：**ESP32-S3 (QFN56) rev v0.2**、**16MB Flash**（厂商 `0x68` / 器件 `0x4018`）、
8MB PSRAM、40MHz 晶振、MAC `90:70:69:f8:d8:1c`、USB-Serial/JTAG（VID `0x303A` PID `0x1001`）。

ROM 直连烧录的**完整顺序**（对着设备里 esptool 4.14 源码逐条核对过）：

| 步骤 | 命令 | 易错点 |
|---|---|---|
| 1 | USB-JTAG 复位 | 不能用经典 DTR/RTS 时序，要用 `USBJTAGSerialReset`；复位后 USB 会重枚举，端口要重开 |
| 2 | `SYNC (0x08)` | 包头 len 填实际长度、chk=0 |
| 3 | 关看门狗 | S3 在 USB-JTAG 下 WDT/SWD 不会被复位，不关的话擦除时芯片被重启（现象：命令无回包、之后 sync 也不响应）。寄存器见 `esp32s3.py: disable_watchdogs()` |
| 4 | **`SPI_ATTACH (0x0D)`** | 8 字节：`u32(0) + 4×0`（非 stub 时的 legacy 参数） |
| 5 | **`SPI_SET_PARAMS (0x0B)`** | 24 字节：`fl_id, total_size, 64K, 4K, 256, 0xFFFF`。**漏了 4/5 两步，`FLASH_BEGIN` 会被 ROM 直接无视**（不报错、不回复） |
| 6 | `FLASH_BEGIN (0x02)` | S2/S3/C3/C6 的 ROM 要 **5 个参数**（第 5 个是加密标志）；4 个参数会回 `0x0501`（`ROM_INVALID_RECV_MSG`）。`erase_size` 用文件长度，不做 4K 对齐 |
| 7 | `FLASH_DATA (0x03)` | 头是 `(本块长度, 序号, 0, 0)`；**校验和初值 `0xEF`、逐字节异或**（`ESP_CHECKSUM_MAGIC`），只覆盖数据块、不含 16 字节头。算错会被回 `0x701` |
| 8 | `FLASH_END (0x04)` | `u32(0)` = 烧完重启 |
| — | 不切波特率 | `CHANGE_BAUD` 只对 stub 或 ESP32 有效，S3 ROM 不支持 |

另外：**除 `FLASH_DATA` 外，所有命令包头里的 checksum 字段一律填 0**（`SYNC` 包头本来就是全 0，
所以它最早能通；`FLASH_BEGIN` 带非 0 校验和时 ROM 会装死）。

### 调试入口（无 UI 也能跑）

```powershell
$adb shell am start -n com.espforge.ide/.MainActivity --ez probe true   # 只探测芯片，不写 flash
$adb shell am start -n com.espforge.ide/.MainActivity --ez flash true   # 连串口 + 烧录
$adb shell am start -n com.espforge.ide/.MainActivity --ez connect true # 只连串口
```

烧录/探测的完整协议交互会同时写进 `files/logs/flash.log`：

```powershell
$adb shell "run-as com.espforge.ide cat files/logs/flash.log"
```

日志里每条命令都有 `→ cmd 0x02，参数 20 字节` 和 `← dir=0x01 op=0x02 len=4 val=0x...`，
排查协议问题时先看这个，不要靠截图猜。

### 电脑侧对照（板子插电脑时）

```powershell
$py -m esptool -p COM7 flash-id                      # 芯片型号/MAC/Flash（走 stub）
$py -m esptool -p COM7 --no-stub flash-id            # ROM 直连能不能通
$py -m esptool -p COM7 --no-stub --chip esp32s3 write-flash --flash-size 16MB 0x0 bootloader.bin ...
```

`--no-stub` 能烧通，说明板子和 ROM 都没问题，App 里烧不了就是上面表格里某一步没对齐。

---

## 十、下一步

1. ~~烧录~~ ✅ 真机验证过（esp32s3；烧完单次复位，不再有 Core1 cache panic）
2. ~~串口面板~~ ✅ 已并入「调试」页左右分屏，真机可用
3. ~~gdbstub 断点调试~~ ✅ 真机验证（见「九·七」「九·八」，15 项 JVM 单测）
4. 资源包重新打包：把第四节的修补预先打进 zip（App 侧仍会幂等检查，双保险）
5. 换一台 Android 设备复测：确认这份 seccomp 杀名单是华为的策略还是 Android 12 通用
6. gdbstub 首次 attach 偶发超时：App 侧已加 `?` 探测兜底，若再复现先复位板子再排查

---

## 十一、常用 adb 命令

```powershell
$env:TEMP='D:\DSH\espstudio\.adbtmp'; $env:TMP=$env:TEMP
$adb='D:\DSH\toolchain\android\android-sdk\platform-tools\adb.exe'

& $adb devices
& $adb install -r app\build\outputs\apk\debug\app-debug.apk
& $adb shell am force-stop com.espforge.ide
& $adb shell am start -n com.espforge.ide/.MainActivity
& $adb shell "run-as com.espforge.ide sh -c 'ls files/pack'"        # 看 App 私有目录
& $adb logcat -d -s EspForge                                        # 只看自己的日志
& $adb shell screencap -p /sdcard/s.png; & $adb pull /sdcard/s.png $env:TEMP\s.png
& $adb shell input tap <x> <y>                                      # 屏幕实际 2200x1440
& $adb shell input text "ls%s-l"                                    # 空格写 %s
& $adb shell input keyevent 66                                      # 回车
```

坐标（实际 2200×1440；截图预览 1596 宽，比例 1.378）：顶栏搜索图标 `(1428,121)`、
终端图标 `(1973,121)`；底部 Dock 标签（y=941）：终端 `(62)`、构建 `(151)`、烧录 `(247)`、
串口 `(343)`、调试 `(438)`、Git `(528)`；
构建面板的图标：▶ 构建 `(1999,933)`、⟳ 清理 `(2058,933)`、🔧 自检 `(2118,933)`、■ 停止 `(2168,933)`。
（要精确坐标时用 `adb shell uiautomator dump /sdcard/ui.xml` 再 pull 下来查 `bounds`。）

构建期的原始日志在 `<project>/build/log/idf_py_stderr_output_*`，cmake 报错先看它。

---

## 十二、许可证与来源

GPL-3.0（沿用 CodePad）。ESP-IDF、GCC 工具链、CMake、Python 等第三方组件许可见
`THIRD_PARTY_NOTICES.md`。原始 CodePad 项目：https://github.com/Bro588/CodePad-Android

---

## 九·六、崩溃回溯解码（「调试」面板）

串口里出现 panic 时自动解析成源码行，不需要 gdb：

```
Guru Meditation Error: Core  0 panic'ed (LoadProhibited). Exception was unhandled.
Backtrace: 0x42009434:0x3fcebd40 0x4200a1c2:0x3fcebd60
```

- `run/PanicDecoder.kt`：解析 `Backtrace:`（**每项是 `PC:SP`，只取冒号前的 PC**），
  调 `xtensa-<chip>-elf-addr2line -f -C -e build/<工程>.elf`，返回 `PanicFrame(addr, func, file, line)`
- `IdeController.serialWrite()` 逐行嗅探：命中 `Guru Meditation` / `panic'ed` / `assert failed`
  记原因；命中 `Backtrace:` 就在后台线程符号化
- 「调试」面板显示帧列表，点任意带源码的帧 → `openFileAt()` 打开文件并 `CP.gotoLine()`
- 自检入口：`adb shell am start -n com.espforge.ide/.MainActivity --ez panic true`
  （读 ELF 里 `app_main` 地址 → 造一行合成 Backtrace → 走完整解析链路）

注意：地址必须是**带调试信息**的 ELF，即 `idf.py build` 产出的 `build/<工程>.elf`；
如果用户清过 `build/` 就会解析不出来（面板会显示 `??`）。
---

## 九·七、断点调试（串口 gdbstub，2026-12-15 接入）

不再依赖 OpenOCD（OpenOCD 那条路在非 root 平板上速度不够且会 SIGSEGV）。直接和 ESP-IDF 自带的
`components/esp_gdbstub` 走 UART RSP。源码在资源包里：`esp-idf/components/esp_gdbstub/`。

### 协议要点（都对照 5.2.5 源码 + JVM 假 gdbstub 验证过）

- **进入**：串口写一个 `0x03`（Ctrl+C），`esp_gdbstub_getfifo()` 扫到后进调试循环，
  发停止包 `$T00000005#..`（注意 signal 是 **8 位十六进制**，不是 GDB 常见的 2 位）；
- **运行/单步**：发 `c` / `s` 之后 gdbstub **不按包帧**回，而是裸吐 `"OK"`；`s` 时先裸 `OK`，
  单步完成再发 `$S05#..`。客户端读包时要把 `$` 之前的所有杂字节丢掉；
- **断点**：`Z0,addr,kind` / `z0,addr,kind`，返回 `OK` 或 `E02`（槽满）；
  `SOC_CPU_BREAKPOINTS_NUM` 对 ESP32 / ESP32-S3 都是 **2**（C3/C6 才有 8/4，本 App 不支持）；
- **脱离**：`k` 让目标继续运行，但 **不会清 `bp_list`**！所以 `detach()` 必须先逐个 `z0` 清断点，
  否则硬件断点留在芯片里，撤销调试后跑着跑着又会掉回 gdbstub；
- **停止在断点上再按继续**：Xtensa 硬件断点在指令执行前命中，PC 停在断点地址时直接 `c` 会立刻重触发。
  `EspDebugger.stepOffCurrentBreakpoints()` 按 GDB 的做法：摘掉该地址断点 → `s` 走一条 → 再把断点下回去；
  所有 `c/s` 入口都先过这一步；
- **单步跳过/进入/跳出**：gdbstub 没有 `vCont;s`/`next`/`finish`，只支持单指令 `s`。
  - 单步进入：客户端循环 `s` 到 `lineKeyAt(pc)` 变化；
  - 单步跳过：逐指令 `s`；遇到 `call*` 就在返回地址下 **临时断点**再 `c`（跳过整个被调函数，回到本行后继续走到行变化）。
    2 个槽都被用户断点占满时退化为逐指令走进被调用函数直到回到返回地址；
  - 跳出：取 a0（清掉高 2 位窗口增量）作返回地址，下临时断点后 `c`；
- **寄存器 g 包**：每个寄存器 4 字节按小端拼十六进制（`gdbstub_hton` + `send_hex`），
  word[0]=pc，word[1..16]=a0..a15，所以 `readRegisters` 要按小端 4 字节还原成 Int；
- **内存 m 包**：按字节逐字节 hex，非法地址回 `E01`；变量/字符串读取走它。

### 调试信息（工具链里只有 GNU binutils，没有 llvm-dwarfdump / gdb）

`ElfDebugInfo` 调资源包里的 `xtensa-<chip>-elf-{addr2line,readelf,objdump}`（均已包 glibc 垫片，
App 进程 seccomp 下可跑；on-device 自检 `adb shell am start -n <pkg>/com.espforge.ide.MainActivity --ez dbgself true`，
日志 tag `EspForgeDebugTest`）：

- 行号 ↔ 地址：`readelf --debug-dump=decodedline`（`Stmt` 的 `x` 列；同一地址多个 view 取最后一条）；
  源文件路径经 `resolveSource()` 按工程内后缀匹配归一到工程相对路径（编辑器 `bpMap` 的 key 一致）；
- 函数/变量/类型：解析 `readelf --debug-dump=info` 的 **GNU 文本格式**（DWARF 5；`DW_AT_high_pc` 是小整数时是长度）；
- 位置列表：解析 `readelf --debug-dump=loc`（DWARF5 `.debug_loclists`，`views at ... for:` 的 offset 作为 list key；
  `-Og` 下大量变量在列表里，不能只认内联块）；
- CFA：解析 `readelf --debug-dump=frames` 的 `.debug_frame` 行（`DW_CFA_def_cfa(_register/_offset)` 逐步更新）；
  `DW_OP_fbreg` = CFA + offset；DWARF 寄存器号 rN 对应 g 包 word[N+1]（r1=a1=sp，r2=a2…）；
- 反汇编：`objdump -d --start-address=.. --stop-address=..` 按函数整段反汇编并缓存，用于判断当前指令是不是 `call*` 与指令长度；
- 变量求值子集：fbreg/breg/reg/addr/lit/const/plus/plus_uconst/deref/stack_value，
  `-O2` 的 `DW_OP_entry_value`/`DW_OP_piece` 显示为 `<无法计算>`（不崩）；类型支持 base/pointer/array/struct/union/typedef/enum；
  `point_t p = { x = 5, y = 7 }` 这种嵌套结构在真机 ELF 自检里验证通过。

### 编辑器断点同步

- JS 仍是红点渲染端，但 **Kotlin 是断点真源**：JS `toggleBreakpoint` → `Android.breakpoints(path, linesJson)`
  （注意 JS 的 `callAndroid` 只支持一个参数，这里直接调 `window.Android.breakpoints(a,b)`）；
- Kotlin 打开文件 `CP.load` 后调 `CP.setBreakpoints(lines)` 把该文件断点推回去；暂停/恢复时
  `applyPauseUi()` 打开对应文件并 `CP.setDebugLine(line,true)`（`revealLineInCenterIfOutsideViewport`）；
- 暂停中改断点 → `debugExec` 上重新 `syncBreakpoints`；运行中改的断点在下次停下时统一同步；
- 行里没有可执行代码 / 超过 2 个槽 → 面板 `debugNotice` 黄字提示，不静默丢弃。

### 调试入口与边界

- UI：底部「调试」面板，Dock 右侧 开始调试 / 继续 / 单步跳过（SkipNext）/ 单步进入（ArrowDownward）/
  跳出（ArrowUpward）/ 停止调试；暂停时顶部显示 `原因 · 函数 · PC` + 可点击 `文件:行`，下面局部变量列表（默认面板高度可显示 4 项左右，可拖高）；
- 运行中按停止：把 `debugDetachReq` 置 true 并写 `0x03` 打断目标；`waitForStop` 带取消宽限 1.5s
  等停止包回来再脱离，避免残留停止包把后续 z0 回复顶错位；
- **已知边界**：`CONFIG_ESP_CONSOLE_USB_SERIAL_JTAG` 时 IDF 5.2 的 `esp_gdbstub_getfifo()` 直接 `return 0; // TODO IDF-7264`，
  所以 S3 原生 USB 串口 Console 下运行时 Ctrl+C 进不去（模板默认走 UART0，CH340/CP210x 可用）；
  没有 `CONFIG_ESP_SYSTEM_GDBSTUB_RUNTIME=y` 的旧固件也进不去（启动失败会在面板给出三条排查提示）；
- 测试：`gradle :app:testDebugUnitTest`（14 项：行表/CFA/位置列表/DWARF/变量求值 + 假 gdbstub 全流程）；
  `debug` 构建带 `applicationIdSuffix ".dev"`，可与已装正式包（不同调试证书）共存。

---

## 九·八、原生 USB-Serial/JTAG 调试（2026-12-15 补丁 + 实机验证）

### 固件补丁（已存 `docs/usb-gdbstub/`，并已应用到平板的 `files/pack/.../esp_gdbstub/src/`）

- `gdbstub_transport.c` USB 分支：`esp_gdbstub_getfifo()` 非阻塞读 RX FIFO 找 `0x03` 并清收包中断；
- `gdbstub.c`：`esp_gdbstub_init()` 在 `CONFIG_ESP_CONSOLE_USB_SERIAL_JTAG` 时挂
  `ETS_USB_SERIAL_JTAG_INTR_SOURCE` + 使能 `SERIAL_OUT_RECV_PKT`；`gdbstub_handle_uart_int()`
  尾部只有 `doDebug` 为真才发裸 `OK`；
- 工程 `blink` 的 `sdkconfig.defaults` 已改为 `CONFIG_ESP_CONSOLE_USB_SERIAL_JTAG=y`，
  `CONFIG_ESP_SYSTEM_GDBSTUB_RUNTIME=y`，`main.c` 为调试演示程序（每秒 tick 一次，`vTaskDelay(pdMS_TO_TICKS(20))`；
  注意 IDF 默认 100Hz tick，`pdMS_TO_TICKS(5)` 会截成 0 导致 task WDT 复位）。

### 平板侧对资源包做的修复（重导 pack 会丢，需重做）

v1.0.0 资源包 `tools/cmake/lib` 缺 Termux 版 libcurl 依赖，cmake 一启动就 "CANNOT LINK"：
补了 `libnghttp2.so`、`libnghttp3.so`、`libngtcp2.so`、`libngtcp2_crypto_ossl.so`、`libssh2.so`
（packages.termux.dev aarch64 deb）和 `libssl.so.4`/`libcrypto.so.4`（openssl 4.1.1）。
补完后 App 内 `idf.py set-target esp32s3` + 构建 71s 成功。

### App 侧协议/逻辑修正（都是真机联调暴露出来的）

1. **单步后的迟到停止包**：真机 `s` 之后先回 `$S05#..`，紧接着又补一份 `$T05#..`；
   以前 `send("g")` 把 `T05` 当寄存器回复 → `寄存器包为空` → 调试被中断。
   现在 `GdbClient.send()` 统一跳过 `T/S/W/X` 开头的停止包（只 `waitForStop` 消费停止包）。
2. **跳出地址还原**：`a0` 低 30 位 + `0x40000000`，再用 `isAfterCall`（`objdump` 校验前一条是 call）
   验证；函数入口（`entry` 未执行）`a0` 还是外层窗口的值，验证不过就退化为逐指令单步。
3. **真机验证项**（左口 / 原生 USB）：开始调试（Ctrl+C 停在 `cpu.c:145`）、断点命中
   （`main.c:12`，局部变量 `a/ b/ sum/ p`）、继续、单步跳过（call 用临时断点）、单步进入、
   跳出（停在 `app_main` `main.c:20`）、停止后目标恢复 tick 输出。
4. 调试失败时 `debugNotice` 以前被旧的 panicFrames 分支挡住看不到，`DebugContent` 非激活态已显示。
5. 首次 `c/s` 之后 `sdkconfig` 里注意 `CONFIG_ESP_CONSOLE_USB_SERIAL_JTAG=y` 时 `esp_gdbstub`
   真实停止信号为 `T0b`（某些入口）需靠 `waitForStop` 的 T/S 通配兼容，现有实现已覆盖。
6. 单测：假 gdbstub 的 `s` 现在会多发 `T05`（复现真机），新增 `stepOutRestoresCall8ReturnAddressFromA0`。

---

## 九·九、本轮：UI 统一 / 烧录复位 / 内置 Git / 终端修复（2026-12-15）

### UI 一致性

- 主工具栏固定三入口：构建（锤子 `Hardware`）/ 烧录 / 调试启动；调试启动**空闲灰色、调试中绿色**，
  点它回到调试面板。继续/单步/停止只在调试面板自己的顶部栏出现。
- 底部面板顶部栏只放「本面板专属」操作；构建/烧录与主工具栏重复的按钮已删。
- 「调试」页左右分屏（左 42% 调试信息 / 右 58% 串口），串口连接/断开/清屏在右侧串口栏；
  烧录自动检测串口、不再跳页。

### 调试/烧录

- 烧录收尾改为**单次干净复位**（`FLASH_END` 留在 loader → RTS 复位一次）。
  之前的「软复位 + 二次 RTS 复位」在 S3 上偶发 Core1 `Cache disabled but cached memory region
  accessed` panic（CPU1 启动自旋窗口被二次复位打断）。
- gdbstub 初始化**延迟到 `main_task`**（调度器启动后）：`esp_gdbstub_init()` 原来在启动早期挂
  USB 中断，CPU1 还在 flash 自旋，cache 一关就 panic。补丁文件
  `docs/usb-gdbstub/app_startup.c`（freertos 组件），与 `gdbstub.c`/`gdbstub_transport.c` 一起
  用 `assets/fwp/apply.sh` 打进资源包。
- attach 超时兜底：先发 `?` 探测，目标已停在 gdbstub（上次会话被强杀）可直接接管。
- ELF 调试信息：磁盘缓存 `.espforge-dbg/<elf>-<size>-<mtime>/` + 工程外 CU 过滤 + 三线程并行，
  首次加载 ~40s → ~9s，命中缓存 ~1s。

### 内置 Git

- `assets/git.zip`：Termux git 2.56.1 + 依赖闭包（libcurl/openssl4/libexpat/libiconv/pcre2/
  zlib/libssh2/nghttp2-3/ngtcp2/zstd/lzma/ca-certificates），已去重（主 `git` 二进制含全部内建
  命令，libexec 只留 remote 助手和 shell 辅助）。
- `Toolchain.ensureGit` 解压后给**所有**文件加执行位；`GitUtil.run` 显式设置 `GIT_EXEC_PATH` /
  `GIT_SSL_CAINFO`（内置 git 不在 Termux 前缀里，这两项缺了远端助手和 https 都会失败）。
- 真机验证：status/add/commit/log 正常，Git 面板显示分支与提交历史。

### 终端

- 提示符路径按当前包名动态剥离前缀（debug 包带 `.dev`，写死包名永远匹配不上），
  `files/projects/<name>[/sub]` → `~/<name>[/sub]`。
- 清屏修复：xterm 的 `term.clear()` 在光标位于第一屏（无滚动）时是 no-op，补发
  `\x1b[2J\x1b[3J\x1b[H` 保证任何状态都生效；「重启会话」随之修好（不再拼在旧行上）。
- `startSession` 并入 `startSessionIn`，顺手修掉 `"PATH=" + env ?: fallback` 的优先级错误。

### 单测

15 项 JVM 单测全部通过（`gradlew :app:testDebugUnitTest`）。
