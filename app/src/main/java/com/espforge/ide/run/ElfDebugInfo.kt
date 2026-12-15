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

    // ------------------------------------------------------------ 调试信息磁盘缓存

    @Volatile
    private var cacheKeyDir: File? = null

    /** 按 ELF 大小+mtime 分目录缓存 readelf 输出，重新构建后自动失效 */
    private fun cacheDir(): File {
        cacheKeyDir?.let { return it }
        val key = elf.name + "-" + elf.length() + "-" + elf.lastModified()
        val d = File(File(projectDir, "build/.espforge-dbg"), key)
        try {
            d.mkdirs()
        } catch (_: Throwable) {
        }
        cacheKeyDir = d
        return d
    }

    private fun readCache(name: String): String? {
        return try {
            val f = File(cacheDir(), name)
            if (f.isFile && f.length() > 0) f.readText() else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun writeCache(name: String, text: String) {
        try {
            val dir = cacheDir()
            val tmp = File(dir, "$name.tmp")
            tmp.writeText(text)
            val f = File(dir, name)
            if (!tmp.renameTo(f)) {
                f.writeText(text)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }

    private fun dumpCached(kind: String, timeoutMs: Long = 30000): String {
        readCache("$kind.txt")?.let { return it }
        val text = runTool("readelf", "--debug-dump=$kind", elf.absolutePath, timeoutMs = timeoutMs)
        writeCache("$kind.txt", text)
        return text
    }

    // ------------------------------------------------------------ 行表

    @Synchronized
    private fun ensureLineTable(): LineTable {
        lineTable?.let { return it }
        val text = dumpCached("decodedline")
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

    @Synchronized
    fun ensureDwarf() {
        if (dwarfInfo != null) return
        // 整包 ELF 的 info 有几十 MB（IDF 几百个编译单元），但调试时只会在工程自己的
        // 源码函数里停住，所以先按 CU 过滤，只留工程源文件对应的编译单元再解析。
        val text = readCache("info-cu.txt") ?: run {
            val raw = runTool("readelf", "--debug-dump=info", elf.absolutePath, timeoutMs = 90000)
            val filtered = filterProjectCus(raw)
            writeCache("info-cu.txt", filtered)
            filtered
        }
        val info = DwarfInfoParser.parse(text)
        dwarfInfo = info
    }

    /** 只保留 DW_AT_name 能解析到工程文件里的编译单元 */
    private fun filterProjectCus(text: String): String {
        val marker = "Compilation Unit @"
        var cuStart = text.indexOf(marker)
        if (cuStart < 0) return text
        val sb = StringBuilder()
        val headEnd = text.lastIndexOf('\n', cuStart).let { if (it < 0) 0 else it + 1 }
        sb.append(text, 0, headEnd)
        var kept = 0
        val n = text.length
        while (cuStart >= 0) {
            val next = text.indexOf(marker, cuStart + marker.length)
            val cuEnd = if (next < 0) n else text.lastIndexOf('\n', next).let { if (it < 0) next else it + 1 }
            val block = text.substring(cuStart, cuEnd)
            if (cuIsProject(block)) {
                sb.append(block)
                kept++
            }
            cuStart = next
        }
        // 一个都没匹配上（路径格式意外变化）时退回全量解析，宁可慢也别没调试信息
        return if (kept > 0) sb.toString() else text
    }

    private fun cuIsProject(block: String): Boolean {
        val tagIdx = block.indexOf("DW_TAG_compile_unit")
        if (tagIdx < 0) return false
        val nameIdx = block.indexOf("DW_AT_name", tagIdx)
        if (nameIdx < 0) return false
        val lineEnd = block.indexOf('\n', nameIdx).let { if (it < 0) block.length else it }
        val colon = block.indexOf(':', nameIdx + "DW_AT_name".length)
        if (colon < 0 || colon > lineEnd) return false
        var v = block.substring(colon + 1, lineEnd).trim()
        // 去掉 (indirect string, offset: 0x..): / (indexed string: 0x..): 前缀
        val rp = v.lastIndexOf("): ")
        if (v.startsWith("(") && rp >= 0) v = v.substring(rp + 3).trim()
        if (v.isEmpty()) return false
        // resolveSource 对绝对路径总是成功（pack 里的 IDF 源码也在磁盘上），
        // 这里必须再要求解析结果落在当前工程目录内，否则会把几百个 IDF 组件 CU 全留下
        val res = resolveSource(v) ?: return false
        val rel = res.first.replace('\\', '/')
        if (rel.startsWith("..") || rel.startsWith("/") || rel.contains("/../")) return false
        return res.second.absolutePath.startsWith(projectDir.absolutePath)
    }

    @Synchronized
    fun ensureFrames() {
        if (frameTable != null) return
        val t = FrameTable.parse(dumpCached("frames"))
        frameTable = t
    }

    @Synchronized
    fun ensureLocLists() {
        if (locLists != null) return
        val t = LocationLists.parse(dumpCached("loc"))
        locLists = t
    }

    /** 调试会话开始前预加载所有调试信息（四份数据并行读/解析，缓存命中时几乎瞬时） */
    override fun prepare(onProgress: (String) -> Unit) {
        onProgress("读取调试信息…")
        val pool = java.util.concurrent.Executors.newFixedThreadPool(3)
        val fLine = pool.submit { ensureLineTable() }
        val fDwarf = pool.submit { ensureDwarf() }
        val fLoc = pool.submit { ensureLocLists() }
        val fFrames = pool.submit { ensureFrames() }
        try {
            fLine.get()
            fDwarf.get()
            fLoc.get()
            fFrames.get()
        } catch (t: Throwable) {
            val cause = (t as? java.util.concurrent.ExecutionException)?.cause ?: t
            throw IllegalStateException(cause.message ?: "读取调试信息失败", cause)
        } finally {
            pool.shutdownNow()
        }
    }

    // ------------------------------------------------------------ 地址 → 源码位置

    override fun symbolize(addr: Long): SourcePos? {
        var func: String? = null
        try {
            ensureDwarf()
            func = dwarfInfo?.funcAt(addr)?.name
        } catch (_: Throwable) {
        }
        // 行号表已经在内存里，直接查（不再为每次暂停起一次 addr2line 进程）
        try {
            val row = ensureLineTable().lineAt(addr)
            if (row != null && row.line > 0) {
                val resolved = resolveSource(row.file)
                if (resolved != null) {
                    return SourcePos(func, row.file, row.line, resolved.first, resolved.second)
                }
            }
        } catch (_: Throwable) {
        }
        val out = runTool(
            "addr2line", "-f", "-C", "-e", elf.absolutePath, "0x%08x".format(addr),
            timeoutMs = 15000,
        )
        val loc = AddrLocation.parse(out) ?: return null
        if (func == null) func = loc.func
        if (!loc.hasSource) return null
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
