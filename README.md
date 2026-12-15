# EspForge

**在 Android 平板上跑完 ESP32 的整个开发循环：写代码 → 编译 → 烧录 → 看日志 → 崩了直接定位到源码行。**

不需要电脑，也不需要联网。内置 ESP-IDF 5.2.5 与 xtensa 交叉工具链，`idf.py build` 就在平板本地执行。

[下载 v1.0.0](https://github.com/Brot588/EspForge/releases/latest) · GPL-3.0 · arm64 / Android 8.0+

![编辑器](docs/espforge-editor.png)

## 功能

- **工程**：官方 ESP-IDF 结构（`CMakeLists.txt` + `main/` + `sdkconfig.defaults`），可原样拿到电脑上编译；支持新建 / 导入 / 导出 / 重命名 / 删除
- **编辑**：Monaco 编辑器，语法高亮、补全、跳转定义、全局搜索，完全离线
- **构建**：App 内直接跑 `idf.py build`，切芯片（ESP32 / ESP32-S3）自动 `set-target`
- **烧录**：USB 直连自动检测串口，自己实现的 esptool 协议；支持 **ESP32-S3 原生 USB-JTAG**，不需要串口芯片；烧完单次干净复位
- **调试**：串口监视与调试信息在同一页面左右分屏——左边是暂停状态 / 局部变量，右边是实时串口日志
- **崩溃定位**：`Guru Meditation` / `Backtrace` 自动解析成 `main.c:42`，点一下就跳到编辑器对应行
- **断点调试**：走 ESP-IDF 自带的串口 gdbstub——UART 口开箱即用，ESP32-S3 原生 USB-Serial/JTAG 打上仓库里的固件补丁后同样可用（见 `docs/usb-gdbstub/`）；行号槽设硬件断点、继续 / 单步跳过 / 单步进入 / 跳出、显示局部变量、暂停行高亮并自动跳到源码（ESP32 / S3 有 2 个硬件断点槽）
- **Git 与终端**：内置 Termux git 2.56（随 APK 分发，首次启动自动解压，状态 / 提交 / diff / 分支面板）；真 PTY，提示符显示 `~/工程名`，`idf.py`、`vim`、`top` 都能跑

## 截图

| 平板里构建 | 烧完直接看串口 |
|---|---|
| ![](docs/espforge-build.png) | ![](docs/espforge-serial.png) |

| 崩溃自动定位 | 点帧跳到源码 |
|---|---|
| ![](docs/espforge-panic.png) | ![](docs/espforge-editor.png) |

## 一次完整流程

1. 新建工程（或导入 zip），选目标芯片
2. 改 `main/main.c`
3. 点顶栏的 **🔨 构建** —— 平板本地编译，日志实时滚在面板里
4. 点 **⚡ 烧录** —— 自动检测串口直接烧，烧完单次复位启动，页面不跳转
5. 崩了？切到 **调试** 面板，右侧串口出现 panic 时会自动解析成源码行，点一下直接跳过去
6. 想单步看变量？点行号槽打断点 → 点顶栏的 **🐛 开始调试**（调试中变绿）；继续 / 单步 / 停止在调试面板顶部栏（固件需开启 `CONFIG_ESP_SYSTEM_GDBSTUB_RUNTIME=y`，新建工程默认已开）

## 安装

1. 下载 [EspForge-1.0.0-arm64.apk](https://github.com/Brot588/EspForge/releases/latest)（arm64，Android 8.0+）
2. 首次打开按提示导入 **ESP-IDF 资源包 zip**（约 351 MB，解压约 1.2 GB；体积太大，不放进 APK）
3. 插上板子 → 连接串口 → 构建 → 烧录

> 平板只有一个 USB-C？把 adb 切到无线，USB 口留给板子：
> `adb tcpip 5555 && adb connect <平板IP>:5555`

## 从源码构建

需要 JDK 17、Android SDK（compileSdk 35）、NDK r27（只为编两个原生库）。

```bash
# 1) 原生库
aarch64-linux-android26-clang -O2 -fPIE -pie   -o app/src/main/assets/execshim                      native/execshim.c
aarch64-linux-android26-clang -O2 -shared -fPIC -o app/src/main/jniLibs/arm64-v8a/libptybridge.so    native/ptybridge.c

# 2) APK
./gradlew assembleDebug     # app/build/outputs/apk/debug/app-debug.apk
```

Windows 上可以用 `build.ps1` 一键构建（会自动找本机工具链）。

内置 git 的 `app/src/main/assets/git.zip` 已随仓库提供（21 MB），克隆后直接构建即可，无需额外准备。

### 资源包（不进仓库）

编译能力依赖一个 ESP-IDF 5.2.5 + xtensa 工具链 + cmake/ninja + python + glibc 的资源包
（351 MiB zip / 1.2 GiB 解压）。生成与校验脚本在 `pack/scripts/`，App 里通过「导入资源包」安装，
导入后会自动解压、补权限、生成垫片并做系统兼容修补。

## 为什么这件事不简单

平板上编译 ESP32 固件，难点不在界面，在下面三件事（细节见 [docs/HANDOFF.md](docs/HANDOFF.md)）：

- **glibc 工具链跑在 bionic 上**：ESP 的 `xtensa-esp32-elf-*` 是 glibc 二进制，Android 直接 exec 找不到 `ld-linux-aarch64.so.1`。
  仓库里有一个 8 KB 的原生 ELF 垫片（`native/execshim.c`），把每个工具变成 `<tool>.real` + 垫片入口，由垫片 `exec` 成
  `ld.so --library-path glibc/lib <tool>.real`。shim 脚本不行（ninja 的 `posix_spawn` 会 127），`patchelf` 也不行（段布局被破坏，`cc1` 段错误）。
- **App 的 seccomp 会杀 glibc**：过滤器用 `KILL_PROCESS` 处理 `set_robust_list`、`rseq`、`faccessat2`、`clone3` 等 syscall，
  而 glibc 启动正好要用其中几个，表现为任何 glibc 程序一 exec 就 `Bad system call`。资源包就绪时会自动做等长指令级修补
  （`svc #0` → `nop`、`faccessat2` → `faccessat`），垫片里再清掉会触发问题的 `GCC_EXEC_PREFIX`。
- **离线且没有 venv**：ESP-IDF 默认认为自己在 venv 里、依赖由 `idf_tools.py` 管理。这里把依赖塞进 `PYTHONPATH` + `.pth`，
  并跳过版本校验。

配套的定位工具也在仓库里：`native/scprobe.c`（探测哪些 syscall 被禁）、`native/sigsysprobe.c`（`LD_PRELOAD` 探针，抓到 SIGSYS 打印 syscall 号）。

## 已知限制

- 只支持 arm64 设备，`targetSdk = 28`（个人/侧载用途）
- 资源包需单独导入，不在 APK 里
- 芯片支持：ESP32、ESP32-S3
- 源码级断点调试走 ESP-IDF 串口 gdbstub（不依赖 OpenOCD/JTAG）：
  - ESP32 / ESP32-S3 只有 2 个硬件断点槽，超出的断点会在调试面板提示未生效；
  - UART 控制台（CH340/CP210x 等）开箱即用；ESP32-S3 原生 USB-Serial/JTAG 在 IDF 5.2 的 gdbstub
    实现不完整（`esp_gdbstub_getfifo()` 是 `TODO IDF-7264`），仓库 `docs/usb-gdbstub/` 提供固件补丁
    （gdbstub USB 收包 + 初始化延迟到调度器启动后），打上后左口同样能调试；
  - 调试期间串口被 gdbstub 独占（调试页右侧的串口视图暂停输出，脱离后恢复）；
  - 崩溃回溯解码（addr2line + `build/*.elf`）仍可用于事后定位

## 目录

```
app/src/main/java/com/espforge/ide/
├─ IdeController.kt   状态中枢：工程/文件/构建/烧录/调试/终端
├─ Ui.kt              Compose 界面（顶栏工具栏、资源管理器、编辑器、底部 Dock）
├─ MainActivity.kt    三个 WebView（编辑器/终端/串口）、软键盘策略
├─ run/Toolchain.kt   ★ 资源包导入/修补/垫片/IDF 环境变量/内置 git 解压
├─ run/EspDebugger.kt ★ gdbstub 调试会话（断点/单步/变量），GdbClient 是 RSP 传输层
├─ run/ElfDebugInfo.kt ★ DWARF 解析与磁盘缓存，PanicDecoder 负责崩溃回溯 → 源码行
├─ serial/            UsbSerial、EspFlasher（esptool 协议）、JtagUsb / RemoteBitbang
├─ fs/                工程、模板、工作区、搜索
└─ term/              PTY（JNI）、TerminalSession
native/               execshim.c、ptybridge.c、scprobe.c、sigsysprobe.c
pack/scripts/         资源包构建与补丁脚本
docs/usb-gdbstub/     ESP32-S3 原生 USB 口调试的固件补丁与说明
docs/HANDOFF.md       ★ 交接文档：现状、修补清单、环境变量、排查方法
docs/DESIGN.md        设计取舍（为什么不用 proot / patchelf / JTAG 等）
```

## 许可证

GPL-3.0（沿用 [CodePad](https://github.com/Brot588/CodePad-Android)）。第三方组件（ESP-IDF、GCC 工具链、CMake、Python 等）
许可见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

本项目与乐鑫（Espressif）无关，仅使用其公开发布的 ESP-IDF 与工具链。

