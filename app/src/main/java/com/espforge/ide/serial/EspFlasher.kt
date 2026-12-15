package com.espforge.ide.serial

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * ESP32 ROM bootloader 串口协议（esptool 的等价实现）。
 *
 * 为什么不用 esptool.py：它依赖 pyserial，而 Android 上没有 tty 节点，
 * UsbManager 给的是一份 fd，套不进 pyserial 的 Serial 类。所以这里直接用
 * Kotlin 实现 SLIP 帧 + 命令包，走 UsbSerial。
 *
 * 只实现「ROM loader」这条路径（不传 stub）：
 *   SYNC → (可选 CHANGE_BAUD) → FLASH_BEGIN / FLASH_DATA / FLASH_END
 * 传 stub 能快 5~10 倍，但需要额外的 MEM_BEGIN 上传和 stub 自己的命令集，
 * 先用 ROM 路径保证能用；115200 下 1MB 大约 2 分钟。
 */
class EspFlasher(
    private val serial: SerialConnection,
    /** 目标芯片，用来决定命令格式（S3/S2/C3 的 FLASH_BEGIN 多一个加密标志） */
    private val chip: String = "esp32",
    private val log: (String) -> Unit = {},
) {

    /** ESP32 之外的芯片（S2/S3/C3/C6…）ROM 的 FLASH_BEGIN 要 5 个参数 */
    private val supportsEncryptedFlash: Boolean get() = chip != "esp32"

    companion object {
        private const val OP_FLASH_BEGIN = 0x02
        private const val OP_FLASH_DATA = 0x03
        private const val OP_FLASH_END = 0x04
        private const val OP_SYNC = 0x08
        private const val OP_CHANGE_BAUD = 0x0F
        private const val OP_ERASE_FLASH = 0xD0
        private const val OP_READ_REG = 0x0A
        private const val OP_WRITE_REG = 0x09
        private const val OP_GET_SECURITY_INFO = 0x14
        private const val OP_SPI_ATTACH = 0x0D
        private const val OP_SPI_SET_PARAMS = 0x0B

        // ---- ESP32-S3 的 RTC_CNTL 寄存器（抄自 esptool targets/esp32s3.py）----
        // USB-JTAG 模式下 WDT/SWD 不会被自动复位，烧录时会把芯片重启，必须先关掉。
        private const val RTCCNTL_BASE = 0x60008000
        private const val RTC_CNTL_WDTCONFIG0_REG = RTCCNTL_BASE + 0x0098
        private const val RTC_CNTL_WDTWPROTECT_REG = RTCCNTL_BASE + 0x00B0
        private const val RTC_CNTL_SWD_CONF_REG = RTCCNTL_BASE + 0x00B4
        private const val RTC_CNTL_SWD_WPROTECT_REG = RTCCNTL_BASE + 0x00B8
        private const val RTC_CNTL_WDT_WKEY = 0x50D83AA1.toInt()
        private const val RTC_CNTL_SWD_WKEY = 0x8F1D312A.toInt()
        private const val RTC_CNTL_SWD_AUTO_FEED_EN = 0x80000000.toInt()
        private const val UARTDEV_BUF_NO = 0x3FCEF14C.toInt()

        private const val SLIP_END = 0xC0
        private const val SLIP_ESC = 0xDB
        private const val SLIP_ESC_END = 0xDC
        private const val SLIP_ESC_ESC = 0xDD

        /** ROM loader 每次最多 1KB，这是硬件限制 */
        private const val BLOCK = 0x400
    }

    class FlashError(message: String) : Exception(message)

    // ------------------------------------------------------------- SLIP 编解码

    private fun slipEncode(payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(payload.size + 8)
        out.write(SLIP_END)
        for (b in payload) {
            val v = b.toInt() and 0xFF
            when (v) {
                SLIP_END -> {
                    out.write(SLIP_ESC); out.write(SLIP_ESC_END)
                }
                SLIP_ESC -> {
                    out.write(SLIP_ESC); out.write(SLIP_ESC_ESC)
                }
                else -> out.write(v)
            }
        }
        out.write(SLIP_END)
        return out.toByteArray()
    }

    private fun slipDecode(raw: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(raw.size)
        var i = 0
        while (i < raw.size) {
            val v = raw[i].toInt() and 0xFF
            if (v == SLIP_ESC && i + 1 < raw.size) {
                i++
                when (raw[i].toInt() and 0xFF) {
                    SLIP_ESC_END -> out.write(SLIP_END)
                    SLIP_ESC_ESC -> out.write(SLIP_ESC)
                    else -> out.write(raw[i].toInt())
                }
            } else {
                out.write(v)
            }
            i++
        }
        return out.toByteArray()
    }

    /** 读到一帧完整 SLIP 包（不含两端的 0xC0） */
    private fun readFrame(timeoutMs: Int): ByteArray {
        val buf = ByteArrayOutputStream(64)
        var started = false
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val chunk = serial.read(60)
            if (chunk.isEmpty()) continue
            for (b in chunk) {
                val v = b.toInt() and 0xFF
                if (v == SLIP_END) {
                    if (started && buf.size() > 0) return buf.toByteArray()
                    started = true
                    buf.reset()
                } else if (started) {
                    buf.write(v)
                }
            }
        }
        throw FlashError("等待芯片响应超时")
    }

    // --------------------------------------------------------------- 命令包

    /**
     * ROM 的数据校验和：初值 ESP_CHECKSUM_MAGIC(0xEF)，**逐字节**异或。
     * 注意不是按 32 位字、也不是从 0 开始——之前就是这么写错才被芯片回 0x701。
     */
    private fun checksum(data: ByteArray): Long {
        var state = 0xEFL
        for (b in data) state = state xor (b.toLong() and 0xFF)
        return state and 0xFF
    }

    private fun u32(v: Int) = byteArrayOf(
        (v and 0xFF).toByte(),
        ((v shr 8) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(),
        ((v shr 24) and 0xFF).toByte(),
    )

    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }

    /**
     * 发一条命令并等响应。返回响应里的 payload（前 2 字节是状态，已校验）。
     */
    private fun command(
        op: Int,
        data: ByteArray = ByteArray(0),
        timeoutMs: Int = 5000,
        /** 包头里的 checksum 字段：esptool 只有 FLASH_DATA 填真校验和，其余一律 0 */
        checksumOverride: Long = 0L,
    ): ByteArray = commandEx(op, data, timeoutMs, checksumOverride).second

    /** 同 command，但把包头里的 val 字段也返回（READ_REG 的返回值就放在那里） */
    private fun commandEx(
        op: Int,
        data: ByteArray = ByteArray(0),
        timeoutMs: Int = 5000,
        checksumOverride: Long = 0L,
        /** 响应里数据部分的长度；>0 时状态字节跟在数据后面（esptool 的 resp_data_len） */
        respDataLen: Int = 0,
    ): Pair<Long, ByteArray> {
        val chk = checksumOverride
        val header = byteArrayOf(
            0x00,
            op.toByte(),
            (data.size and 0xFF).toByte(),
            ((data.size shr 8) and 0xFF).toByte(),
            (chk and 0xFF).toByte(),
            ((chk shr 8) and 0xFF).toByte(),
            ((chk shr 16) and 0xFF).toByte(),
            ((chk shr 24) and 0xFF).toByte(),
        )
        val packet = slipEncode(concat(header, data))
        log("→ cmd 0x%02X，参数 %d 字节".format(op, data.size))
        if (serial.write(packet) < 0) throw FlashError("串口写入失败")

        // ROM 有时会把上一条命令的响应（比如 SYNC 的回包）留在缓冲里，
        // 所以这里按 esptool 的做法：丢弃不匹配的帧继续等，直到超时。
        val deadline = System.currentTimeMillis() + timeoutMs
        var frame: ByteArray
        while (true) {
            val remain = (deadline - System.currentTimeMillis()).toInt()
            if (remain <= 0) throw FlashError("等待芯片响应超时（命令 0x%02X）".format(op))
            val f = try {
                slipDecode(readFrame(remain))
            } catch (e: FlashError) {
                throw FlashError("等待芯片响应超时（命令 0x%02X，已发出 %d 字节）".format(op, data.size))
            }
            if (f.size < 8) {
                log("← 帧太短：${f.size} 字节")
                continue
            }
            val dir = f[0].toInt() and 0xFF
            val respOp = f[1].toInt() and 0xFF
            val len = (f[2].toInt() and 0xFF) or ((f[3].toInt() and 0xFF) shl 8)
            val val4 = (f[4].toLong() and 0xFF) or ((f[5].toLong() and 0xFF) shl 8) or
                ((f[6].toLong() and 0xFF) shl 16) or ((f[7].toLong() and 0xFF) shl 24)
            log("← dir=0x%02X op=0x%02X len=%d val=0x%08X".format(dir, respOp, len, val4))
            if (dir != 0x01 || respOp != op) continue
            frame = f
            break
        }
        val size = (frame[2].toInt() and 0xFF) or ((frame[3].toInt() and 0xFF) shl 8)
        val hdrVal = (frame[4].toLong() and 0xFF) or ((frame[5].toLong() and 0xFF) shl 8) or
            ((frame[6].toLong() and 0xFF) shl 16) or ((frame[7].toLong() and 0xFF) shl 24)
        if (size <= 0) {
            if (hdrVal != 0L) throw FlashError("芯片返回错误 0x%X（命令 0x%02X）".format(hdrVal, op))
            return hdrVal to ByteArray(0)
        }
        if (frame.size < 8 + size) throw FlashError("响应长度不足")
        val payload = frame.copyOfRange(8, 8 + size)
        if (respDataLen > 0) {
            // 数据在前、状态字节在后
            if (payload.size >= respDataLen + 2) {
                val st = (payload[respDataLen].toInt() and 0xFF) or
                    ((payload[respDataLen + 1].toInt() and 0xFF) shl 8)
                if (st != 0) throw FlashError("芯片返回错误状态 0x%02X（命令 0x%02X）".format(st, op))
                return hdrVal to payload.copyOfRange(0, respDataLen)
            }
            return hdrVal to payload
        }
        if (payload.size >= 2) {
            val status = (payload[0].toInt() and 0xFF) or ((payload[1].toInt() and 0xFF) shl 8)
            if (status != 0) throw FlashError("芯片返回错误状态 0x%02X（命令 0x%02X）".format(status, op))
            return hdrVal to payload.copyOfRange(2, payload.size)
        }
        return hdrVal to payload
    }

    /**
     * 探测板子：芯片身份、安全状态、关键寄存器。只读，不改芯片状态。
     * 返回可展示的键值对（同时写进日志）。
     */
    fun probeChip(): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        fun add(k: String, v: String) {
            out.add(k to v)
            log("$k：$v")
        }
        log("=== 板子探测 ===")
        if (serial.isUsbJtag) {
            log("USB-JTAG 复位进下载模式…")
            serial.usbJtagReset()
        } else {
            serial.resetIntoBootloader()
        }
        if (!sync(4)) {
            log("! 同步失败：芯片没有进入 ROM 下载模式")
            return out
        }
        log("已进入 ROM bootloader")

        add("串口", serial.name)
        add("原生 USB-JTAG", if (serial.isUsbJtag) "是" else "否（USB-UART 桥）")
        try {
            add("UARTDEV_BUF_NO", "0x%X（4 = USB-JTAG）".format(readReg(UARTDEV_BUF_NO)))
        } catch (_: Throwable) {
        }
        try {
            add("CHIP_MAGIC", "0x%08X".format(readReg(0x40001000)))
        } catch (_: Throwable) {
        }

        try {
            val (_, data) = commandEx(OP_GET_SECURITY_INFO, ByteArray(0), 5000, respDataLen = 20)
            if (data.size >= 20) {
                val flags = u32At(data, 0)
                val chipId = u32At(data, 12)
                val apiVer = u32At(data, 16)
                add("芯片", chipNameOf(chipId))
                add("芯片 ID", chipId.toString())
                add("API 版本", apiVer.toString())
                add("安全启动", if (flags and 1 != 0) "已启用" else "未启用")
                add("安全下载模式", if (flags and (1 shl 2) != 0) "已启用" else "未启用")
                add("USB 禁用位", if (flags and (1 shl 8) != 0) "已置位" else "未置位")
                add("软件关闭 JTAG", if (flags and (1 shl 6) != 0) "是" else "否")
            } else {
                log("SECURITY_INFO 返回 ${data.size} 字节：${hexOf(data)}")
            }
        } catch (t: Throwable) {
            log("安全信息读取失败：${t.message ?: "?"}")
        }
        log("=== 探测结束（未修改芯片） ===")
        return out
    }

    private fun chipNameOf(id: Int): String = when (id) {
        0 -> "ESP32"
        2 -> "ESP32-S2"
        5 -> "ESP32-C3"
        9 -> "ESP32-S3"
        12 -> "ESP32-C2"
        13 -> "ESP32-C6"
        16 -> "ESP32-H2"
        18 -> "ESP32-P4"
        20 -> "ESP32-C61"
        23 -> "ESP32-C5"
        else -> "未知（chip_id=$id）"
    }

    private fun u32At(b: ByteArray, off: Int): Int {
        if (b.size < off + 4) return 0
        return (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)
    }

    private fun hexOf(b: ByteArray): String =
        b.joinToString("") { "%02X".format(it.toInt() and 0xFF) }

    // ------------------------------------------------------- 寄存器读写/看门狗

    private fun readReg(addr: Int): Int {
        val (v, payload) = commandEx(OP_READ_REG, u32(addr), 5000)
        if (v != 0L) return v.toInt()
        if (payload.size >= 4) {
            return (payload[0].toInt() and 0xFF) or ((payload[1].toInt() and 0xFF) shl 8) or
                ((payload[2].toInt() and 0xFF) shl 16) or ((payload[3].toInt() and 0xFF) shl 24)
        }
        return 0
    }

    private fun writeReg(addr: Int, value: Int, mask: Int = -1, delayUs: Int = 0) {
        command(OP_WRITE_REG, concat(u32(addr), u32(value), u32(mask), u32(delayUs)), 5000)
    }

    /**
     * USB-JTAG 下 WDT/SWD 不会被自动复位，FLASH_BEGIN 开始擦除时会把芯片重启
     * （表现就是无回包、之后 sync 也不响应）。这里照 esp32s3.py 的
     * disable_watchdogs() 关掉它们。
     */
    private fun disableWatchdogs() {
        writeReg(RTC_CNTL_WDTWPROTECT_REG, RTC_CNTL_WDT_WKEY)
        writeReg(RTC_CNTL_WDTCONFIG0_REG, 0)
        writeReg(RTC_CNTL_WDTWPROTECT_REG, 0)

        writeReg(RTC_CNTL_SWD_WPROTECT_REG, RTC_CNTL_SWD_WKEY)
        val swd = readReg(RTC_CNTL_SWD_CONF_REG)
        log("  SWD_CONF=0x%08X".format(swd))
        writeReg(RTC_CNTL_SWD_CONF_REG, swd or RTC_CNTL_SWD_AUTO_FEED_EN)
        writeReg(RTC_CNTL_SWD_WPROTECT_REG, 0)
    }

    // ---------------------------------------------------------------- 握手

    /** 同步：让 ROM loader 认识我们，返回芯片在 loader 里上报的寄存器值 */
    fun sync(attempts: Int = 7): Boolean {
        val payload = concat(byteArrayOf(0x07, 0x07, 0x12, 0x20), ByteArray(32) { 0x55 })
        repeat(attempts) { i ->
            try {
                log(if (i == 0) "同步芯片…" else "重试同步（${i + 1}/$attempts）…")
                // SYNC 包：包头 len=36、chk=0，与 esptool 的 _sync_packet 一致
                val syncHdr = byteArrayOf(
                    0x00, OP_SYNC.toByte(), payload.size.toByte(), (payload.size shr 8).toByte(),
                    0, 0, 0, 0,
                )
                serial.write(slipEncode(concat(syncHdr, payload)))
                val frame = slipDecode(readFrame(3000))
                if (frame.size >= 2) {
                    log("← SYNC 回包 ${frame.size} 字节，op=0x%02X".format(frame[1].toInt() and 0xFF))
                }
                if (frame.size >= 2 && (frame[1].toInt() and 0xFF) == OP_SYNC) {
                    // ROM 可能回了多帧 SYNC，清掉残留，别污染下一条命令
                    serial.drain()
                    return true
                }
            } catch (_: Throwable) {
            }
        }
        return false
    }

    /** 切换波特率，失败就退回原波特率 */
    fun changeBaud(newBaud: Int, oldBaud: Int): Boolean {
        return try {
            log("切换波特率到 $newBaud…")
            command(OP_CHANGE_BAUD, concat(u32(newBaud), u32(oldBaud)), 5000)
            Thread.sleep(50)
            if (!serial.setBaud(newBaud)) return false
            serial.drain()
            val ok = sync(3)
            if (!ok) {
                serial.setBaud(oldBaud)
                serial.drain()
                log("新波特率不通，退回 $oldBaud")
            }
            ok
        } catch (t: Throwable) {
            log("切换波特率失败：${t.message}")
            serial.setBaud(oldBaud)
            false
        }
    }

    // ---------------------------------------------------------------- 擦除

    fun eraseFlash() {
        log("擦除整片 flash（可能要十几秒）…")
        command(OP_ERASE_FLASH, u32(0), 60000)
        log("擦除完成")
    }

    // ---------------------------------------------------------------- 烧录

    private fun flashBegin(offset: Int, size: Int) {
        val blocks = (size + BLOCK - 1) / BLOCK
        fun payload(erase: Int, withFlag: Boolean): ByteArray {
            var p = concat(u32(erase), u32(blocks), u32(BLOCK), u32(offset))
            // S2/S3/C3/C6 的 ROM 要求第 5 个字：是否加密写入（0 = 不加密）
            if (withFlag) p = concat(p, u32(0))
            return p
        }
        // esptool 的 get_erase_size 直接返回文件长度（不做 4K 对齐）。
        // 不同芯片/ROM 对参数个数和 erase_size 的容忍度不一样，这里依次试，
        // 每次失败后都发一次 SYNC 探测芯片是否还活着，把结论写进日志。
        val attempts = listOf(
            Triple(size, true, "5 参数 + erase=文件长度"),
            Triple(size, false, "4 参数 + erase=文件长度"),
            Triple((size + 0xFFF) and 0xFFF.inv(), true, "5 参数 + 4K 对齐"),
        )
        var last: Throwable? = null
        for ((erase, flag, desc) in attempts) {
            try {
                log("FLASH_BEGIN（$desc，erase=$erase，blocks=$blocks）")
                command(OP_FLASH_BEGIN, payload(erase, flag), 20000)
                return
            } catch (t: Throwable) {
                last = t
                log("  ↳ 失败：${t.message ?: "?"}")
                val alive = sync(2)
                log(if (alive) "  芯片仍在响应（命令参数问题）" else "  芯片已无响应（复位/掉电/卡死）")
                if (!alive && serial.isUsbJtag) {
                    log("  重新进入下载模式再试…")
                    serial.usbJtagReset()
                    sync(3)
                }
            }
        }
        throw FlashError("FLASH_BEGIN 全部参数组合都失败：${last?.message ?: "?"}")
    }

    private fun flashData(seq: Int, chunk: ByteArray) {
        // esptool: struct.pack("<IIII", len(data), seq, 0, 0) + data
        // 注意第一个字是**本块长度**，不是序号；校验和只覆盖数据本身（不含这个头）
        val header = concat(u32(chunk.size), u32(seq), u32(0), u32(0))
        command(OP_FLASH_DATA, concat(header, chunk), 20000, checksumOverride = checksum(chunk))
    }

    private fun flashEnd(reboot: Boolean) {
        command(OP_FLASH_END, u32(if (reboot) 0 else 1), 30000)
    }

    /**
     * 烧一个文件。返回写入字节数。
     * 进度回调参数：已写字节 / 总字节
     */
    fun flashFile(offset: Int, data: ByteArray, onProgress: (Int, Int) -> Unit = { _, _ -> }) {
        val total = data.size
        log("写入 0x%08X  %d 字节".format(offset, total))
        flashBegin(offset, total)
        var seq = 0
        var pos = 0
        while (pos < total) {
            val n = minOf(BLOCK, total - pos)
            val chunk = data.copyOfRange(pos, pos + n)
            // 和 esptool 一致：最后一块按实际长度发，不补齐
            flashData(seq, chunk)
            seq++
            pos += n
            onProgress(pos, total)
        }
    }

    // ----------------------------------------------------------- 上层入口

    data class Image(val offset: Int, val file: File)

    /** 读 flasher_args.json 里记录的目标芯片（idf.py 写的 extra_esptool_args.chip） */
    fun parseChip(projectDir: File): String? {
        val f = File(projectDir, "build/flasher_args.json")
        if (!f.isFile) return null
        return try {
            JSONObject(f.readText())
                .optJSONObject("extra_esptool_args")
                ?.optString("chip")
                ?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    /** 解析 idf.py 生成的 build/flasher_args.json */
    fun parseFlasherArgs(projectDir: File): Pair<List<Image>, Map<String, String>> {
        val f = File(projectDir, "build/flasher_args.json")
        if (!f.isFile) throw FlashError("找不到 build/flasher_args.json —— 先构建一次")
        val o = JSONObject(f.readText())
        val files = o.optJSONObject("flash_files") ?: throw FlashError("flasher_args.json 里没有 flash_files")
        val images = ArrayList<Image>()
        val keys = files.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val off = k.removePrefix("0x").toLong(16).toInt()
            val rel = files.getString(k)
            val file = File(projectDir, "build/$rel")
            if (!file.isFile) {
                // 有些 IDF 版本写的是相对 build 目录的路径
                val alt = File(projectDir, rel)
                if (alt.isFile) images.add(Image(off, alt))
                else throw FlashError("固件文件缺失：$rel")
            } else {
                images.add(Image(off, file))
            }
        }
        images.sortBy { it.offset }
        val settings = HashMap<String, String>()
        o.optJSONObject("flash_settings")?.let { s ->
            for (k in listOf("flash_mode", "flash_size", "flash_freq")) {
                if (s.has(k)) settings[k] = s.getString(k)
            }
        }
        return images to settings
    }

    /**
     * 完整流程：复位进 bootloader → 同步 → 烧所有 image → 硬复位。
     */
    fun flashAll(
        images: List<Image>,
        baud: Int = 115200,
        fastBaud: Int = 460800,
        eraseFirst: Boolean = false,
        onProgress: (String, Int, Int) -> Unit = { _, _, _ -> },
    ) {
        val totalBytes = images.sumOf { it.file.length().toInt() }
        log("共 ${images.size} 个文件，$totalBytes 字节")

        // 复位进 ROM bootloader：原生 USB-JTAG 和 USB-UART 桥的时序不一样
        if (serial.isUsbJtag) {
            log("检测到原生 USB-Serial/JTAG，用 USB-JTAG 复位时序")
            serial.usbJtagReset()
        } else {
            serial.resetIntoBootloader()
        }
        var ok = sync(if (serial.isUsbJtag) 4 else 7)
        if (!ok && serial.isUsbJtag) {
            // USB-JTAG 复位会让芯片重新枚举，原来的端口就失效了
            log("端口可能随芯片复位重新枚举，重连串口…")
            if (serial.reconnect()) ok = sync(7)
        }
        if (!ok) {
            throw FlashError(
                if (serial.isUsbJtag) {
                    "芯片没有响应：按住板子上的 BOOT 键点一下 RST（或拔插一次 USB）再点烧录"
                } else {
                    "芯片没有响应。检查：板子是否进了下载模式、USB 线是否只供电、串口芯片驱动是否匹配"
                }
            )
        }
        log("已进入 ROM bootloader")

        // USB-JTAG 下看门狗不会自动复位，不关掉的话 FLASH_BEGIN 擦除时芯片会被 WDT 重启
        if (serial.isUsbJtag && chip == "esp32s3") {
            try {
                log("UARTDEV_BUF_NO=0x%X（4 表示 USB-JTAG）".format(readReg(UARTDEV_BUF_NO)))
            } catch (_: Throwable) {
            }
            log("关闭 RTC/SWD 看门狗…")
            try {
                disableWatchdogs()
                log("看门狗已关闭")
            } catch (t: Throwable) {
                log("看门狗关闭失败：${t.message ?: "?"}（继续尝试烧录）")
            }
        }

        // ROM 必须先打开 SPI Flash 引脚并告知参数，否则 FLASH_BEGIN 会被直接无视
        // （esptool --no-stub 打印的 "Enabling default SPI flash mode..." / "Configuring flash size..."）
        try {
            val needBytes = images.maxOfOrNull { it.offset + it.file.length().toInt() } ?: 0
            val flashSize = maxOf(4 * 1024 * 1024, ((needBytes + 0xFFFFF) / 0x100000) * 0x100000)
            log("配置 SPI Flash 参数（total_size=$flashSize）…")
            // SPI_ATTACH：hspi_arg=0，非 stub 时再补 4 字节 legacy 参数
            command(OP_SPI_ATTACH, concat(u32(0), byteArrayOf(0, 0, 0, 0)), 5000)
            // SPI_SET_PARAMS：fl_id/total_size/block/sector/page/status_mask
            command(
                OP_SPI_SET_PARAMS,
                concat(
                    u32(0), u32(flashSize), u32(64 * 1024), u32(4 * 1024), u32(256), u32(0xFFFF),
                ),
                5000,
            )
            log("SPI 参数已设置")
        } catch (t: Throwable) {
            log("SPI 参数设置失败：${t.message ?: "?"}（继续尝试）")
        }

        // 原生 USB 的速率由 USB 决定，CHANGE_BAUD 在 S3/S2/C3 的 ROM 里也不支持
        if (serial.isUsbJtag) {
            log("原生 USB 不需要切波特率，保持 $baud")
        } else if (fastBaud > baud) {
            if (changeBaud(fastBaud, baud)) log("当前波特率 $fastBaud") else log("继续用 $baud")
        }

        if (eraseFirst) eraseFlash()

        var done = 0
        for (img in images) {
            val data = img.file.readBytes()
            val name = img.file.name
            flashFile(img.offset, data) { pos, total ->
                onProgress(name, done + pos, totalBytes.coerceAtLeast(1))
            }
            done += data.size
        }

        log("复位芯片…")
        // ROM 留在 loader（参数 1），再用 RTS 做一次干净硬复位：只复位一次。
        // 既不能在启动半路二次复位，也不能只靠 FLASH_END 软复位（S3 原生 USB 下会卡在 ROM 横幅）。
        try {
            flashEnd(reboot = false)
        } catch (_: Throwable) {
        }
        Thread.sleep(100)
        try {
            serial.hardReset()
        } catch (_: Throwable) {
        }
        Thread.sleep(60)
        log("烧录完成")
    }
}
