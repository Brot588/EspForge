package com.espforge.ide.run

import java.io.File

/** 一条崩溃回溯帧 */
data class PanicFrame(
    val addr: Long,
    val func: String?,
    val file: String?,
    val line: Int,
) {
    val hasSource: Boolean get() = file != null && line > 0

    /** 只留文件名，面板里够用 */
    fun shortFile(): String = file?.substringAfterLast('/') ?: "??"

    fun display(): String {
        val where = if (hasSource) "${shortFile()}:$line" else "??"
        val fn = func ?: "??"
        return "0x%08X  %-10s %s".format(addr, fn, where)
    }
}

/**
 * ESP-IDF 的 panic 输出解析 + 用工具链的 addr2line 把地址变成源码位置。
 *
 * 串口里长这样：
 *   Guru Meditation Error: Core  0 panic'ed (LoadProhibited). Exception was unhandled.
 *   Backtrace: 0x42008b3a:0x3fcebd40 0x4200a1c2:0x3fcebd60 0x4200b0d1:0x3fcebd90
 *
 * 第二段（冒号后面）是栈指针，解析时只取 PC。
 */
object PanicDecoder {

    private val addrRe = Regex("0x([0-9a-fA-F]{6,8})")

    /** 一行是不是 panic 原因；是就返回它 */
    fun reasonOf(line: String): String? {
        val t = line.trim()
        return when {
            t.isEmpty() -> null
            t.startsWith("Guru Meditation Error") -> t
            t.startsWith("abort()") -> t
            t.contains("panic'ed") -> t
            t.startsWith("assert failed") -> t
            t.contains("Stack canary watchpoint") -> t
            else -> null
        }
    }

    /** 一行里如果带 Backtrace:，抽出 PC 列表（每项是 PC:SP，只要冒号前的 PC） */
    fun addressesOf(line: String): List<Long>? {
        val idx = line.indexOf("Backtrace:")
        if (idx < 0) return null
        val tail = line.substring(idx + "Backtrace:".length)
        val out = tail.split(Regex("\\s+"))
            .mapNotNull { tok ->
                val pc = tok.substringBefore(':').trim()
                if (!pc.startsWith("0x", ignoreCase = true)) return@mapNotNull null
                pc.removePrefix("0x").removePrefix("0X").toLongOrNull(16)
            }
        return out.ifEmpty { null }
    }

    /** 找工程里带调试信息的 ELF（优先与工程同名） */
    fun findElf(projectDir: File): File? {
        val build = File(projectDir, "build")
        if (!build.isDirectory) return null
        val cands = (build.listFiles() ?: emptyArray())
            .filter { it.isFile && it.name.endsWith(".elf") }
        return cands.firstOrNull { it.nameWithoutExtension == projectDir.name } ?: cands.firstOrNull()
    }

    /**
     * 用 xtensa 工具链的 addr2line 解析地址。
     * 返回的 frame 顺序和传入地址一致。
     */
    fun symbolize(projectDir: File, chip: String, addrs: List<Long>): List<PanicFrame> {
        if (addrs.isEmpty()) return emptyList()
        val elf = findElf(projectDir) ?: return emptyList()
        val a2l = File(Toolchain.xtensaDir(chip), "bin/xtensa-$chip-elf-addr2line")
        if (!a2l.isFile) return emptyList()

        val cmd = ArrayList<String>(6 + addrs.size)
        cmd += a2l.absolutePath
        cmd += "-f"
        cmd += "-C"
        cmd += "-e"
        cmd += elf.absolutePath
        addrs.forEach { cmd += "0x%08x".format(it) }

        val text = try {
            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            pb.environment().putAll(Toolchain.env(chip))
            val p = pb.start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)
            out
        } catch (_: Throwable) {
            return emptyList()
        }

        // -f 模式：每个地址两行（函数名、file:line）
        val lines = text.lines().filter { it.isNotBlank() }
        val frames = ArrayList<PanicFrame>(addrs.size)
        var i = 0
        for (addr in addrs) {
            val func = lines.getOrNull(i)?.trim()
            val loc = lines.getOrNull(i + 1)?.trim()
            i += 2
            var file: String? = null
            var lineNo = 0
            if (loc != null && loc.contains(':')) {
                val cut = loc.lastIndexOf(':')
                val f = loc.substring(0, cut)
                val n = loc.substring(cut + 1).toIntOrNull() ?: 0
                if (f.isNotEmpty() && !f.startsWith("??") && n > 0) {
                    file = f
                    lineNo = n
                }
            }
            frames.add(
                PanicFrame(
                    addr = addr,
                    func = func?.takeIf { it.isNotEmpty() && it != "??" && it != "???" },
                    file = file,
                    line = lineNo,
                )
            )
        }
        return frames
    }
}
