package com.espforge.ide.run

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.IOException

/** 调试通道抽象：真机上是 USB 串口，单元测试里可以换成内存管道 */
interface RspIo {
    fun write(data: ByteArray)

    /** 最多等待 timeoutMs 毫秒，返回读到的字节（超时返回空数组） */
    fun read(timeoutMs: Int): ByteArray
}

open class RspException(message: String) : IOException(message)

class RspTimeoutException(message: String) : RspException(message)

class RspCancelledException(message: String) : RspException(message)

/** 目标上报的一次停止事件（断点 / 单步 / Ctrl+C） */
data class RspStop(val signal: Int, val raw: String) {
    val isTrap: Boolean get() = signal == 5 || signal == 2
}

/**
 * GDB Remote Serial Protocol 客户端（ESP-IDF 串口 gdbstub 够用版）。
 *
 * 和通用 GDB 的差异（都对照过 ESP-IDF 5.2.5 的 esp_gdbstub 源码）：
 * - 没有 ack 流程：gdbstub 不要求也不校验 '+'，自己发完不管对端是否回 ack；
 * - 继续（c）之后 gdbstub 会先吐一段裸的 "OK"（没有 `$` 包帧），再恢复运行；
 * - 单步（s）之后先吐裸 "OK"，真正停下时再发 `$S05#..`；
 * - 停止包是 `T00000005`（8 位十六进制 signal）或 `S05`；
 * - 寄存器 g 包每个寄存器 4 字节，按目标字节序（小端）排成十六进制：
 *   word[0]=pc，word[1..16]=a0..a15，word[17..]=lbeg/lend/...（Xtensa regfile 顺序）；
 * - 内存读写 m/M、硬件断点 Z0/z0（ESP32/S3 只有 2 个槽）、`k` 脱离。
 */
class GdbClient(
    private val io: RspIo,
    /** gdbstub 用 `$O<hex>` 包转发目标 stdout/stderr */
    var onConsole: ((String) -> Unit)? = null,
) {

    private val rx = ArrayDeque<Int>()

    // ------------------------------------------------------------ 底层收发

    fun writeRaw(data: ByteArray) {
        try {
            io.write(data)
        } catch (t: Throwable) {
            throw RspException("串口写入失败：${t.message ?: "未知错误"}")
        }
    }

    private fun checksum(s: String): Int {
        var sum = 0
        for (b in s.toByteArray(Charsets.ISO_8859_1)) sum = (sum + (b.toInt() and 0xff)) and 0xff
        return sum
    }

    private fun encodePacket(command: String): ByteArray {
        // 命令里不会出现 $ # } *，不需要转义
        return "$$command#%02x".format(checksum(command)).toByteArray(Charsets.ISO_8859_1)
    }

    /** 发一个包但不等回复（c / s / k 用） */
    fun sendNoReply(command: String) {
        writeRaw(encodePacket(command))
    }

    private fun readByte(deadline: Long): Int {
        while (rx.isEmpty()) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) return -1
            val chunk = try {
                io.read(left.coerceAtMost(120L).toInt().coerceAtLeast(1))
            } catch (t: Throwable) {
                throw RspException("串口读取失败：${t.message ?: "未知错误"}")
            }
            for (b in chunk) rx.addLast(b.toInt() and 0xff)
        }
        return rx.removeFirst()
    }

    /**
     * 读下一个合法包（已解转义）。超时返回 null。
     * 包帧之间出现的杂字节（裸 "OK"、'+'、日志等）直接跳过。
     */
    private fun nextPacket(deadline: Long): String? {
        while (true) {
            var c = readByte(deadline)
            if (c < 0) return null
            if (c != '$'.code) continue

            val raw = ByteArrayOutputStream()
            while (true) {
                c = readByte(deadline)
                if (c < 0) return null
                if (c == '#'.code) break
                raw.write(c)
            }
            val h1 = readByte(deadline)
            val h2 = readByte(deadline)
            if (h1 < 0 || h2 < 0) return null
            val expect = hexVal(h1) * 16 + hexVal(h2)
            val bytes = raw.toByteArray()
            var sum = 0
            for (b in bytes) sum = (sum + (b.toInt() and 0xff)) and 0xff
            if (expect != sum) {
                // 校验错：按 GDB 习惯回一个 '-'，继续等下一包
                try {
                    io.write(byteArrayOf('-'.code.toByte()))
                } catch (_: Throwable) {
                }
                continue
            }

            // 解转义：} 后一字节 ^ 0x20
            val sb = StringBuilder(bytes.size)
            var i = 0
            while (i < bytes.size) {
                val b = bytes[i].toInt() and 0xff
                if (b == '}'.code && i + 1 < bytes.size) {
                    sb.append(((bytes[i + 1].toInt() and 0xff) xor 0x20).toChar())
                    i += 2
                } else {
                    sb.append(b.toChar())
                    i++
                }
            }
            return sb.toString()
        }
    }

    private fun hexVal(c: Int): Int = when {
        c >= '0'.code && c <= '9'.code -> c - '0'.code
        c >= 'a'.code && c <= 'f'.code -> c - 'a'.code + 10
        c >= 'A'.code && c <= 'F'.code -> c - 'A'.code + 10
        else -> 0
    }

    /**
     * 发送命令并等一个包回复。目标用 `$O..` 转发的日志会回调 onConsole 后继续等。
     * 超时抛 [RspTimeoutException]。
     */
    fun send(command: String, timeoutMs: Int = 4000): String {
        sendNoReply(command)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val p = nextPacket(deadline)
                ?: throw RspTimeoutException("等待 gdbstub 回复超时（$command）")
            if (p.startsWith("O") && p.length > 1 && p != "OK") {
                emitConsole(p.substring(1))
                continue
            }
            // 串口 gdbstub 在目标停下后会多发一份停止包：单步 's' 先回 $S05，紧接着又补一个
            // $T05（调试入口还是从 uart_int 进来时也会带一份）。这类停止包和当前命令的
            // 回复无关（真正在等停止包的只有 waitForStop），先丢掉，否则会被当成 g 的
            // 寄存器回复——之前单步后读寄存器拿到 "T05" 报「寄存器包为空」就是这么来的。
            if (p.startsWith("T") || p.startsWith("S") || p.startsWith("W") || p.startsWith("X")) {
                continue
            }
            return p
        }
    }

    private fun emitConsole(hex: String) {
        try {
            val sb = StringBuilder()
            var i = 0
            while (i + 1 < hex.length) {
                val v = hex.substring(i, i + 2).toIntOrNull(16) ?: break
                sb.append(v.toChar())
                i += 2
            }
            onConsole?.invoke(sb.toString())
        } catch (_: Throwable) {
        }
    }

    /**
     * 探测目标是否已经停在 gdbstub 命令循环里（上次调试被强杀、或 panic 直接进了 gdbstub）。
     * 正在等命令的 gdbstub 会对 `?` 立刻回一个停止包；目标在正常运行时不会有响应。
     */
    fun probeAttached(timeoutMs: Int = 800): Boolean {
        sendNoReply("?")
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val p = nextPacket(deadline) ?: return false
            if (p.startsWith("T") || p.startsWith("S")) return true
            if (p.startsWith("O") && p.length > 1) emitConsole(p.substring(1))
        }
    }

    /**
     * 目标恢复运行后，等它再次停下（断点/单步/Ctrl+C）。
     * 这段时间里可能收到目标日志（$O..）和裸 "OK"，都忽略/回调。
     */
    fun waitForStop(
        timeoutMs: Int = 60 * 60 * 1000,
        cancel: (() -> Boolean)? = null,
    ): RspStop {
        val deadline = System.currentTimeMillis() + timeoutMs
        var cancelDeadline = 0L
        while (true) {
            val now = System.currentTimeMillis()
            if (now >= deadline) throw RspTimeoutException("等待目标停下超时")
            // 用户要求停止：先给目标 1.5s 把我们发的 Ctrl+C 停止包吐出来，
            // 这样后面的清断点/脱离不会和残留的停止包错位；超过才强行取消。
            if (cancel?.invoke() == true) {
                if (cancelDeadline == 0L) cancelDeadline = now + 1500
                if (now >= cancelDeadline) throw RspCancelledException("已取消等待")
            } else {
                cancelDeadline = 0L
            }
            // 拆成短时间片轮询取消标志（目标掉线/断电时 UI 的「停止」不会卡死）
            val slice = minOf(deadline - now, 200L)
            val p = nextPacket(now + slice)
            if (p == null) continue
            when {
                p.startsWith("T") || p.startsWith("S") -> {
                    val hex = p.substring(1).takeWhile { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }
                    val sig = hex.toIntOrNull(16) ?: 5
                    return RspStop(sig, p)
                }
                p.startsWith("W") || p.startsWith("X") -> {
                    val code = p.substring(1).substringBefore(';').toIntOrNull(16) ?: 0
                    return RspStop(code, p)
                }
                p.startsWith("O") && p.length > 1 -> emitConsole(p.substring(1))
                else -> {
                    // 其它包（例如延迟到达的 OK）忽略
                }
            }
        }
    }

    // ------------------------------------------------------------ 寄存器 / 内存

    /** GDB RSP 游程编码：c*<n> 表示字符 c 重复 (n-29) 次 */
    private fun decodeRle(text: String): String {
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '*' && sb.isNotEmpty() && i + 1 < text.length) {
                val count = text[i + 1].code - 29
                val last = sb[sb.length - 1]
                repeat(count.coerceAtLeast(0).coerceAtMost(4096)) { sb.append(last) }
                i += 2
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    /**
     * 读全部寄存器（g 包）。
     * 返回 32 位无符号字数组：word[0]=PC，word[1]=a0 … word[16]=a15。
     */
    fun readRegisters(timeoutMs: Int = 3000): IntArray {
        val raw = send("g", timeoutMs)
        if (raw.isEmpty() || raw[0] == 'E') throw RspException("读取寄存器失败（$raw）")
        val hex = decodeRle(raw)
        val words = hex.length / 8
        if (words == 0) throw RspException("寄存器包为空")
        val out = IntArray(words)
        for (i in 0 until words) {
            var v = 0
            for (b in 0 until 4) {
                val idx = i * 8 + b * 2
                val byte = hex.substring(idx, idx + 2).toIntOrNull(16) ?: 0
                v = v or (byte shl (8 * b))
            }
            out[i] = v
        }
        return out
    }

    fun readMemory(addr: Long, len: Int, timeoutMs: Int = 3000): ByteArray? {
        if (len <= 0 || len > 4096) return null
        val reply = send("m%x,%x".format(addr and 0xffffffffL, len), timeoutMs)
        if (reply.isEmpty() || reply[0] == 'E') return null
        val hex = decodeRle(reply)
        val n = minOf(len, hex.length / 2)
        if (n <= 0) return null
        val out = ByteArray(n)
        for (i in 0 until n) {
            val b = hex.substring(i * 2, i * 2 + 2).toIntOrNull(16) ?: return null
            out[i] = b.toByte()
        }
        return out
    }

    /** 连续小块读内存，读不满返回已有字节 */
    fun readMemoryChunked(addr: Long, len: Int): ByteArray {
        val out = ByteArrayOutputStream()
        var off = 0
        while (off < len) {
            val n = minOf(256, len - off)
            val part = readMemory(addr + off, n) ?: break
            out.write(part)
            if (part.size < n) break
            off += n
        }
        return out.toByteArray()
    }

    // ------------------------------------------------------------ 断点 / 执行

    /** 在 addr 处下硬件断点。返回 "OK" 或 "E02"（槽位满） */
    fun setBreakpoint(addr: Long, kind: Int = 2): String =
        send("Z0,%x,%x".format(addr and 0xffffffffL, kind))

    fun clearBreakpoint(addr: Long, kind: Int = 2): String =
        send("z0,%x,%x".format(addr and 0xffffffffL, kind))

    fun continueExecution() {
        sendNoReply("c")
    }

    fun stepInstruction() {
        sendNoReply("s")
    }

    /** 脱离 gdbstub，让目标继续运行（调用方先清掉所有硬件断点） */
    fun detach() {
        sendNoReply("k")
    }

    /** 运行时打断：向串口写 Ctrl+C（0x03），gdbstub 的 UART 中断会接管 */
    fun interrupt() {
        writeRaw(byteArrayOf(0x03))
    }
}
