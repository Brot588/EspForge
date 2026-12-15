package com.espforge.ide.run

import com.espforge.ide.fs.Workspace
import java.io.File
import java.util.concurrent.TimeUnit

/** 一条反汇编指令（只需要地址、助记符、字节长度） */
data class AsmInst(val addr: Long, val mnemonic: String, val operands: String, val len: Int) {
    val isCall: Boolean
        get() = mnemonic.startsWith("call") || mnemonic.startsWith("callx")
}

/**
 * 从 build 目录的 .elf 里查调试信息：源码行 ↔ 地址、当前函数的变量。
 *
 * 工具全部来自资源包里的 xtensa 交叉工具链（addr2line / readelf / objdump），
 * 它们已经被 Toolchain 包过 glibc 垫片，App 进程里可以直接跑。
 * 行号表、DWARF、栈帧规则按 ELF 缓存，一次调试会话只加载一次。
 */
class ElfDebugInfo(
    val chip: String,
    val elf: File,
    val projectDir: File,
) : DebugElf {

    data class SourcePos(val func: String?, val rawFile: String, val line: Int, val relPath: String, val file: File) {
        val hasSource: Boolean get() = line > 0
    }

    private val binDir = File(Toolchain.xtensaDir(chip), "bin")

    @Volatile
    private var lineTable: LineTable? = null

    @Volatile
    private var dwarfInfo: DwarfInfo? = null

    @Volatile
    private var locLists: LocationLists? = null

    @Volatile
    private var frameTable: FrameTable? = null

    private val resolvedSources = HashMap<String, Pair<String, File>?>()

    // ------------------------------------------------------------ 工具执行

    private fun runTool(tool: String, vararg args: String, timeoutMs: Long = 30000): String {
        val exe = File(binDir, "xtensa-$chip-elf-$tool")
        if (!exe.isFile) throw IllegalStateException("工具链里缺少 ${exe.name}")
        try {
            val pb = ProcessBuilder(listOf(exe.absolutePath) + args)
            pb.directory(projectDir)
            pb.redirectErrorStream(true)
            pb.environment().clear()
            pb.environment().putAll(Toolchain.env(chip))
            val p = pb.start()
            val text = p.inputStream.bufferedReader().use { it.readText() }
            if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                try {
                    p.destroyForcibly()
                } catch (_: Throwable) {
                }
                return text
            }
            return text
        } catch (t: Throwable) {
            throw IllegalStateException("${exe.name} 执行失败：${t.message ?: "未知错误"}")
        }
    }

    // ------------------------------------------------------------ 源码路径解析

    /** 把编译器记录的路径（可能是别处的绝对路径/相对路径）解析到工程里的真实文件 */
    @Synchronized
    fun resolveSource(raw: String): Pair<String, File>? {
        val key = raw.trim()
        if (key.isEmpty()) return null
        resolvedSources[key]?.let { return it }
        val norm = key.replace('\\', '/')
        val result: Pair<String, File>? = run {
            val direct = File(norm)
            if (direct.isFile) {
                return@run Workspace.relativePath(projectDir, direct) to direct
            }
            val parts = norm.split('/').filter { it.isNotEmpty() }
            for (k in parts.size downTo 1) {
                val rel = parts.subList(parts.size - k, parts.size).joinToString("/")
                val cand = File(projectDir, rel)
                if (cand.isFile) return@run Workspace.relativePath(projectDir, cand) to cand
            }
            null
        }
        resolvedSources[key] = result
        return result
    }

    // ------------------------------------------------------------ 行表

    private fun ensureLineTable(): LineTable {
        lineTable?.let { return it }
        val text = runTool("readelf", "--debug-dump=decodedline", elf.absolutePath)
        val raw = LineTable.parse(text)
        val fileMap = HashMap<String, String>()
        for (r in raw.rows) {
            if (fileMap.containsKey(r.file)) continue
            val res = resolveSource(r.file)
            fileMap[r.file] = res?.first ?: r.file.replace('\\', '/')
        }
        val resolved = LineTable(raw.rows.map { it.copy(file = fileMap[it.file] ?: it.file) })
        lineTable = resolved
        return resolved
    }

    /** 源文件（工程相对路径，如 main/main.c）+ 行号 → 第一条语句的地址 */
    override fun addressOfLine(relPath: String, line: Int): Long? {
        val key = relPath.replace('\\', '/').removePrefix("./")
        return ensureLineTable().addressOf(key, line)
    }

    fun lineAt(addr: Long): LineRow? = ensureLineTable().lineAt(addr)

    override fun lineKeyAt(pc: Long): Pair<String, Int>? {
        val r = ensureLineTable().lineAt(pc) ?: return null
        if (r.line <= 0) return null
        return r.file to r.line
    }

    // ------------------------------------------------------------ DWARF

    fun ensureDwarf() {
        if (dwarfInfo != null) return
        val info = DwarfInfoParser.parse(runTool("readelf", "--debug-dump=info", elf.absolutePath, timeoutMs = 60000))
        dwarfInfo = info
    }

    fun ensureFrames() {
        if (frameTable != null) return
        val t = FrameTable.parse(runTool("readelf", "--debug-dump=frames", elf.absolutePath))
        frameTable = t
    }

    fun ensureLocLists() {
        if (locLists != null) return
        val t = LocationLists.parse(runTool("readelf", "--debug-dump=loc", elf.absolutePath))
        locLists = t
    }

    /** 调试会话开始前预加载所有调试信息 */
    override fun prepare(onProgress: (String) -> Unit) {
        onProgress("读取行号表…")
        ensureLineTable()
        onProgress("读取 DWARF 类型/函数…")
        ensureDwarf()
        onProgress("读取变量位置表…")
        ensureLocLists()
        onProgress("读取栈帧规则…")
        ensureFrames()
    }

    // ------------------------------------------------------------ 地址 → 源码位置

    override fun symbolize(addr: Long): SourcePos? {
        val out = runTool(
            "addr2line", "-f", "-C", "-e", elf.absolutePath, "0x%08x".format(addr),
            timeoutMs = 15000,
        )
        val loc = AddrLocation.parse(out) ?: return null
        var func = loc.func
        if (func == null) {
            try {
                ensureDwarf()
                func = dwarfInfo?.funcAt(addr)?.name
            } catch (_: Throwable) {
            }
        }
        if (!loc.hasSource) {
            return null
        }
        val resolved = resolveSource(loc.file!!)
            ?: return SourcePos(func, loc.file!!, loc.line, loc.file!!.replace('\\', '/'), File(loc.file!!))
        return SourcePos(func, loc.file!!, loc.line, resolved.first, resolved.second)
    }

    // ------------------------------------------------------------ 变量

    override fun variablesAt(
        pc: Long,
        regs: IntArray,
        readMem: (Long, Int) -> ByteArray?,
    ): List<Pair<String, String>> {
        ensureDwarf()
        ensureLocLists()
        ensureFrames()
        val info = dwarfInfo ?: return emptyList()
        val func = info.funcAt(pc) ?: return emptyList()
        val values = DwarfValues(info, locLists ?: LocationLists.parse(""), frameTable ?: FrameTable.parse(""))
        return values.variables(func, pc, regs, readMem)
    }

    fun functionAt(pc: Long): DwarfFunc? {
        return try {
            ensureDwarf()
            dwarfInfo?.funcAt(pc)
        } catch (_: Throwable) {
            null
        }
    }

    // ------------------------------------------------------------ 当前指令

    // 按函数缓存的 disasm：单步跳过判断 call / 取指令长度，避免每条指令都起一次 objdump
    private val funcDisasm = HashMap<Long, Map<Long, AsmInst>>()

    private fun disasmForFunctionOf(pc: Long): Map<Long, AsmInst> {
        val range = try {
            ensureFrames()
            frameTable?.rangeAt(pc)
        } catch (_: Throwable) {
            null
        } ?: try {
            functionAt(pc)?.let { it.low to it.high }
        } catch (_: Throwable) {
            null
        } ?: return emptyMap()
        funcDisasm[range.first]?.let { return it }
        val (low, high) = range
        val out = runTool(
            "objdump", "-d",
            "--start-address=0x%x".format(low),
            "--stop-address=0x%x".format(high),
            elf.absolutePath,
            timeoutMs = 15000,
        )
        val map = HashMap<Long, AsmInst>()
        val re = Regex("""^\s*([0-9a-fA-F]+):\s+([0-9a-fA-F]+)\s+([a-zA-Z][a-zA-Z0-9_.]*)\s*(.*)$""")
        for (line in out.lineSequence()) {
            val m = re.find(line) ?: continue
            val a = m.groupValues[1].toLongOrNull(16) ?: continue
            val bytes = m.groupValues[2]
            map[a] = AsmInst(a, m.groupValues[3], m.groupValues[4].trim(), bytes.length / 2)
        }
        if (map.isNotEmpty()) funcDisasm[range.first] = map
        return map
    }

    /** 反汇编 [addr, addr+span) 的一小段 */
    fun disassemble(addr: Long, span: Int = 16): List<AsmInst> {
        val out = runTool(
            "objdump", "-d",
            "--start-address=0x%x".format(addr),
            "--stop-address=0x%x".format(addr + span),
            elf.absolutePath,
            timeoutMs = 15000,
        )
        val list = ArrayList<AsmInst>()
        val re = Regex("""^\s*([0-9a-fA-F]+):\s+([0-9a-fA-F]+)\s+([a-zA-Z][a-zA-Z0-9_.]*)\s*(.*)$""")
        for (line in out.lineSequence()) {
            val m = re.find(line) ?: continue
            val a = m.groupValues[1].toLongOrNull(16) ?: continue
            val bytes = m.groupValues[2]
            list.add(AsmInst(a, m.groupValues[3], m.groupValues[4].trim(), bytes.length / 2))
        }
        return list
    }

    /** ret 是否紧跟在一条 call 指令之后（校验 a0 还原出的返回地址） */
    override fun isAfterCall(ret: Long): Boolean {
        val list = try {
            disassemble(ret - 8, 8)
        } catch (_: Throwable) {
            return false
        }
        return list.any { it.isCall && it.addr < ret && it.addr + it.len == ret }
    }

    /** 如果 pc 处是一条 call 指令，返回返回地址（pc + 指令长度） */
    override fun callReturnAddress(pc: Long): Long? {
        val inst = disasmForFunctionOf(pc)[pc] ?: return null
        if (!inst.isCall) return null
        if (inst.len <= 0 || inst.len > 8) return null
        return pc + inst.len
    }
}
