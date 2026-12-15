# ESP32-S3 原生 USB-Serial/JTAG 上的 gdbstub 补丁（IDF 5.2.5）

ESP-IDF 5.2.5 的 `components/esp_gdbstub` 在 `CONFIG_ESP_CONSOLE_USB_SERIAL_JTAG=y`
下把 `esp_gdbstub_getfifo()` 写成了 `return 0; // TODO: IDF-7264`，并且 `esp_gdbstub_init()`
固定把 gdbstub 挂到 `ETS_UART0_INTR_SOURCE`。所以左边 Type-C（ESP32-S3 原生 USB）口
运行时按 Ctrl+C 进不了调试。本目录的补丁把这条链路补全，**改的是固件源码，不是 App**。

## 改了哪三处

`freertos/app_startup.c`：

- 把 `esp_gdbstub_init()` 从 `esp_startup_start_app()` 挪到 `main_task`（调度器启动之后）。
  原来在启动阶段装 USB 中断，会让 CPU1 在启动自旋窗口偶发
  `Core 1 panic'ed (Cache disabled but cached memory region accessed)`；
- `esp_startup_start_app_other_cores()` 加 `IRAM_ATTR`，它的等待循环从此不会因 cache 关闭而取指异常。

`gdbstub_transport.c`（`#if CONFIG_ESP_CONSOLE_USB_SERIAL_JTAG` 分支）：

- `esp_gdbstub_getfifo()`：循环非阻塞读 `usb_serial_jtag_ll_read_rxfifo()`，读到 `0x03`
  （Ctrl+C）返回 1；同时清 `USB_SERIAL_JTAG_INTR_SERIAL_OUT_RECV_PKT` 状态位。

`gdbstub.c`：

- `esp_gdbstub_init()`：USB 控制台时 `esp_intr_alloc(ETS_USB_SERIAL_JTAG_INTR_SOURCE, ...)`
  并只使能 `SERIAL_OUT_RECV_PKT` 收包中断；UART 控制台保持原样。
- `gdbstub_handle_uart_int()` 结尾：只有本次确实进入过调试循环（`doDebug`）才发裸 `OK`/flush，
  避免普通控制台输入和无关中断在串口里凭空吐出 "OK"。

## 怎么用

1. 把三个 `.c` 文件覆盖到资源包对应位置：
   - `app_startup.c` → `esp-idf/components/freertos/app_startup.c`
   - `gdbstub.c`、`gdbstub_transport.c` → `esp-idf/components/esp_gdbstub/src/`
   （PC 上则是 `$IDF_PATH/components/...`）。
2. 工程 `sdkconfig.defaults` 里确认：
   ```
   CONFIG_ESP_CONSOLE_USB_SERIAL_JTAG=y
   # CONFIG_ESP_CONSOLE_UART_DEFAULT is not set
   CONFIG_ESP_SYSTEM_GDBSTUB_RUNTIME=y
   ```
   换控制台后要删掉旧的 `sdkconfig` 与 `build/` 重新全量编译（或 `idf.py set-target esp32s3`）。
3. 烧录后把线插到板子的**原生 USB（USB&OTG）口**，EspForge 里连串口 →
   调试面板点「开始调试」。

没有打补丁的固件，原生 USB 口只能烧录/看日志（该口本身支持下载模式），无法断点调试；
UART 口（CH340/CP210x/CH343P）不需要本补丁。

## 验证记录（ESP32-S3 / IDF 5.2.5）

- 停在 idle 时 Ctrl+C 进入、断点命中、继续、单步跳过/进入、跳出、停止后恢复运行全部通过；
- 真机 gdbstub 单步后会在 `$S05#..` 之后再补发一个 `$T05#..`，客户端要丢掉这类迟到停止包；
- 跳出用的 `a0`：call8 把高两位换成 callinc，还原地址是
  `(a0 & 0x3fffffff) | 0x40000000`（S3 代码在 0x420xxxxx / 0x4037xxxx）。
