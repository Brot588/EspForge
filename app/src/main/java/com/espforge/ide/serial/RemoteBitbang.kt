package com.espforge.ide.serial

import android.content.Context
import android.hardware.usb.UsbDevice
import java.net.ServerSocket
import java.net.Socket

/**
 * 把 ESP32-S3 的 USB-JTAG 暴露成 OpenOCD 的 `remote_bitbang` 适配器。
 *
 * 协议（openocd `src/jtag/drivers/remote_bitbang.c`）：
 *  - 客户端每个字节 = 一个 TCK 电平设置：`'0' + (TCK<<2 | TMS<<1 | TDI)`
 *  - 只有 TCK=1 的字节需要回一个字节 `'0'`/`'1'`（TDO）
 *  - `'r'/'s'/'t'/'u'` = TRST/SRST 电平；`'R'` = 复位；`'Q'` = 断开；`'B'/'b'` = 闪烁指示灯
 *
 * 这样 OpenOCD（任何平台）只要 `adapter driver remote_bitbang` 指向本机端口，
 * 就能用平板上的 USB-JTAG 调试板子。
 */
class RemoteBitbang(
    private val ctx: Context,
    private val dev: UsbDevice,
    private val port: Int = 5555,
    private val log: (String) -> Unit = {},
) {

    @Volatile
    private var running = false
    private var server: ServerSocket? = null
    private var thread: Thread? = null
    private val jtag = JtagUsb(ctx, dev)

    val listenPort: Int get() = port

    fun start(): Boolean {
        if (!jtag.open(divisor = 1)) {
            log("remote_bitbang: 打开 USB-JTAG 接口失败")
            return false
        }
        val ss = try {
            ServerSocket(port)
        } catch (t: Throwable) {
            log("remote_bitbang: 监听 $port 失败：${t.message}")
            jtag.close()
            return false
        }
        server = ss
        running = true
        thread = Thread({
            try {
                while (running) {
                    val client = ss.accept()
                    log("remote_bitbang: 客户端接入 ${client.inetAddress.hostAddress}")
                    serve(client)
                }
            } catch (t: Throwable) {
                if (running) log("remote_bitbang: ${t.message ?: "连接异常"}")
            } finally {
                jtag.close()
                log("remote_bitbang: 已停止")
            }
        }, "remote-bitbang").also { it.start() }
        log("remote_bitbang: 监听 0.0.0.0:$port")
        return true
    }

    private fun serve(client: Socket) {
        try {
            client.tcpNoDelay = true
            val ins = client.getInputStream()
            val outs = client.getOutputStream()
            var clocks = 0
            var reads = 0
            while (running) {
                val b = ins.read()
                if (b < 0) break
                val c = b.toChar()
                when {
                    c in '0'..'7' -> {
                        // 只设置 TCK/TMS/TDI，不回数据
                        val v = c - '0'
                        val tck = (v shr 2) and 1
                        val tms = (v shr 1) and 1
                        val tdi = v and 1
                        jtag.setLines(tms, tdi, tck)
                        clocks++
                    }
                    c == 'R' -> {
                        // Read request：采样 TDO，回一个字节
                        val tdo = jtag.readTdo()
                        outs.write(if (tdo == 1) '1'.code else '0'.code)
                        outs.flush()
                        reads++
                    }
                    c == 'r' || c == 's' || c == 't' || c == 'u' -> {
                        // Reset trst/srst：S3 的 SETIO 也支持这两位，暂时只记录
                        log("remote_bitbang: 复位线 $c")
                    }
                    c == 'Q' -> break
                    c == 'B' || c == 'b' -> {}
                }
            }
            log("remote_bitbang: 会话结束，共 $clocks 个时钟 / $reads 次采样")
        } catch (t: Throwable) {
            log("remote_bitbang: 会话异常 ${t.message ?: "?"}")
        } finally {
            try {
                client.close()
            } catch (_: Throwable) {
            }
        }
    }

    fun stop() {
        running = false
        try {
            server?.close()
        } catch (_: Throwable) {
        }
        server = null
        try {
            jtag.close()
        } catch (_: Throwable) {
        }
    }
}
