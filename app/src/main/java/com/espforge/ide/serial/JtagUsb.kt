package com.espforge.ide.serial

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager

/**
 * ESP32-S3 原生 USB-JTAG 的位级引擎。
 *
 * 协议取自 openocd-esp32 的 `src/jtag/drivers/esp_usb_jtag.c`：
 *  - 命令按 **4 bit 半字节**打包，高半字节在前，一条命令一个半字节
 *  - `CMD_CLK(tdo,tdi,tms)` = (tdoReq?4:0) | (tms?2:0) | (tdi?1:0)  → 0..7
 *  - `CMD_RST(srst)` = 0x8|srst，`CMD_FLUSH` = 0xA，`CMD_REP(r)` = 0xC|(r&3)
 *  - 每个带 tdoReq 的 CLK 会在 IN 端点产生 1 bit，按字节 **LSB 先行** 排列
 *  - `CMD_FLUSH` 之后必须读走所有挂起的 TDO 位
 *
 * 有了这一层，就能在上面实现 JTAG 状态机、IDCODE、以及 remote_bitbang 服务。
 */
class JtagUsb(private val ctx: Context, private val dev: UsbDevice) {

    private companion object {
        const val CMD_FLUSH = 0xA
        const val CMD_RST = 0x8
        const val TIMEOUT_MS = 500
        const val OUT_EP_SZ = 64
    }

    private var conn: UsbDeviceConnection? = null
    private var epOut: UsbEndpoint? = null
    private var epIn: UsbEndpoint? = null
    private var iface: android.hardware.usb.UsbInterface? = null

    private val buf = ByteArray(OUT_EP_SZ * 32)
    private var nibbles = 0
    private var pendingBits = 0
    private var inBuf = ByteArray(0)
    private var inBitPos = 0

    val isOpen: Boolean get() = conn != null

    /** 接口 1 = JTAG（接口 0 是 CDC 串口）；找不到就退回 vendor-specific 接口 */
    fun open(divisor: Int? = null): Boolean {
        val mgr = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        if (!mgr.hasPermission(dev)) return false
        val c = mgr.openDevice(dev) ?: return false
        val itf = (0 until dev.interfaceCount).map { dev.getInterface(it) }.firstOrNull { it.id == 1 }
            ?: (0 until dev.interfaceCount).map { dev.getInterface(it) }
                .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC }
            ?: run { c.close(); return false }

        var o: UsbEndpoint? = null
        var i: UsbEndpoint? = null
        for (k in 0 until itf.endpointCount) {
            val ep = itf.getEndpoint(k)
            if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
            if (ep.direction == UsbConstants.USB_DIR_OUT) o = ep else i = ep
        }
        if (o == null || i == null || !c.claimInterface(itf, true)) {
            c.close()
            return false
        }
        conn = c
        iface = itf
        epOut = o
        epIn = i
        // VEND_JTAG_SETDIV：bmRequestType 0x40（vendor/out/device），bRequest 0
        if (divisor != null) {
            try {
                c.controlTransfer(0x40, 0, divisor, 0, null, 0, TIMEOUT_MS)
            } catch (_: Throwable) {
            }
        }
        return true
    }

    fun close() {
        try {
            iface?.let { conn?.releaseInterface(it) }
        } catch (_: Throwable) {
        }
        try {
            conn?.close()
        } catch (_: Throwable) {
        }
        conn = null
        iface = null
        epOut = null
        epIn = null
    }

    private fun addNibble(cmd: Int) {
        val idx = nibbles / 2
        if (idx >= buf.size) return
        if (nibbles % 2 == 0) {
            buf[idx] = ((cmd and 0xF) shl 4).toByte()
        } else {
            buf[idx] = (buf[idx].toInt() or (cmd and 0xF)).toByte()
        }
        nibbles++
    }

    /** 一个 JTAG 时钟：设置 TMS/TDI，可选采样 TDO */
    fun clk(tms: Int, tdi: Int, capture: Boolean) {
        val cmd = (if (capture) 4 else 0) or (if (tms != 0) 2 else 0) or (if (tdi != 0) 1 else 0)
        addNibble(cmd)
        if (capture) pendingBits++
    }

    /** 发出缓冲里的命令，并把 TDO 位读回来 */
    fun flush() {
        addNibble(CMD_FLUSH)
        if (nibbles % 2 == 1) addNibble(CMD_FLUSH)
        val n = nibbles / 2
        val c = conn ?: return
        val out = epOut ?: return
        var written = 0
        while (written < n) {
            val chunk = buf.copyOfRange(written, n)
            val w = try {
                c.bulkTransfer(out, chunk, chunk.size, TIMEOUT_MS)
            } catch (_: Throwable) {
                -1
            }
            if (w <= 0) break
            written += w
        }
        nibbles = 0

        val need = (pendingBits + 7) / 8
        pendingBits = 0
        inBuf = ByteArray(0)
        inBitPos = 0
        if (need <= 0) return
        val inp = epIn ?: return
        val arr = ByteArray(need)
        var got = 0
        while (got < need) {
            val tmp = ByteArray(need - got)
            val r = try {
                c.bulkTransfer(inp, tmp, tmp.size, TIMEOUT_MS)
            } catch (_: Throwable) {
                -1
            }
            if (r <= 0) break
            System.arraycopy(tmp, 0, arr, got, r)
            got += r
        }
        inBuf = arr
    }

    /** 取一个 TDO 位（按字节 LSB 先行） */
    fun readBit(): Int {
        val byteIdx = inBitPos / 8
        if (byteIdx >= inBuf.size) return 0
        val bit = (inBuf[byteIdx].toInt() shr (inBitPos % 8)) and 1
        inBitPos++
        return bit
    }

    fun readBits(count: Int): Long {
        var v = 0L
        for (i in 0 until count) {
            if (readBit() != 0) v = v or (1L shl i)
        }
        return v
    }

    /**
     * 逐线控制（VEND_JTAG_SETIO=1 / VEND_JTAG_GETTDO=2）。
     * 比命令流慢，但最直观：设 TMS/TDI/TCK → 读 TDO。
     */
    private fun setio(tms: Int, tdi: Int, tck: Int): Boolean {
        val d = (if (tdi != 0) 1 else 0) or (if (tms != 0) 2 else 0) or (if (tck != 0) 4 else 0)
        val r = try {
            conn?.controlTransfer(0x40, 1, d, 0, null, 0, TIMEOUT_MS) ?: -1
        } catch (_: Throwable) {
            -1
        }
        return r >= 0
    }

    private fun getTdo(): Int {
        val b = ByteArray(1)
        val r = try {
            conn?.controlTransfer(0xC0, 2, 0, 0, b, 1, TIMEOUT_MS) ?: -1
        } catch (_: Throwable) {
            -1
        }
        return if (r == 1) (b[0].toInt() and 1) else -1
    }

    /** 逐线控制（给 remote_bitbang 用） */
    fun setLines(tms: Int, tdi: Int, tck: Int): Boolean = setio(tms, tdi, tck)

    /** 读 TDO（给 remote_bitbang 用），-1 = 失败 */
    fun readTdo(): Int = getTdo()

    /** 一个时钟周期，返回 TDO 位（-1 表示读失败） */
    fun bitbangClock(tms: Int, tdi: Int): Int {
        setio(tms, tdi, 0)
        setio(tms, tdi, 1)
        val tdo = getTdo()
        setio(tms, tdi, 0)
        return tdo
    }

    /** 用逐线方式读 IDCODE，返回 null 表示 TDO 读失败 */
    fun readIdcodeBitbang(): Long? {
        repeat(5) { bitbangClock(1, 0) }        // TAP 复位
        bitbangClock(0, 0)                       // RTI
        bitbangClock(1, 0)                       // Select-DR
        bitbangClock(0, 0)                       // Capture-DR
        bitbangClock(0, 0)                       // Shift-DR
        var v = 0L
        var ok = false
        for (i in 0 until 32) {
            val bit = bitbangClock(if (i == 31) 1 else 0, 0)
            if (bit < 0) return null
            ok = true
            if (bit != 0) v = v or (1L shl i)
        }
        bitbangClock(0, 0)                        // Update-DR → RTI
        return if (ok) v else null
    }

    /** TAP 复位：TMS 连续 5 个时钟为 1（不采样） */
    fun tapReset() {
        repeat(5) { clk(1, 0, false) }
        flush()
    }

    /**
     * 读 IDCODE：TAP→Shift-DR，移 32 位。
     * ESP32-S3 的 Xtensa TAP 正常应返回 0x120034E5 之类的值。
     */
    fun readIdcode(): Long {
        tapReset()
        clk(1, 0, false) // Reset → Idle
        clk(0, 0, false) // Idle → 进 RTI
        clk(1, 0, false) // Select-DR
        clk(0, 0, false) // Capture-DR
        clk(0, 0, false) // Shift-DR
        for (i in 0 until 32) clk(if (i == 31) 1 else 0, 0, true)
        flush()
        val v = readBits(32)
        clk(0, 0, false) // Update-DR → RTI
        flush()
        return v
    }
}
