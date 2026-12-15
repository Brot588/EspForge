package com.espforge.ide.run

/**
 * 纯 Kotlin 的调试信息解析（不依赖 Android，方便 JVM 单元测试）。
 *
 * 输入都是 xtensa 工具链（GNU binutils 2.39）的文本输出：
 *  - `readelf --debug-dump=decodedline`  → [LineTable]
 *  - `readelf --debug-dump=info`         → [DwarfInfo]
 *  - `readelf --debug-dump=loc`          → [LocationLists]
 *  - `readelf --debug-dump=frames`       → [FrameTable]
 *
 * 注意：ESP-IDF 默认 -Og + GCC 12 生成的是 DWARF 5，变量位置经常是
 * `.debug_loclists` 里的位置列表，不能只认内联表达式。
 */

// ---------------------------------------------------------------- 行号表

data class LineRow(val file: String, val line: Int, val addr: Long, val stmt: Boolean)

class LineTable(val rows: List<LineRow>) {

    /** 某文件某行对应的语句地址（优先 is_stmt，取地址最小的那条） */
    fun addressOf(fileKey: String, line: Int): Long? {
        val cands = rows.filter { it.line == line && sameFile(it.file, fileKey) }
        if (cands.isEmpty()) return null
        val stmt = cands.filter { it.stmt }
        return (stmt.ifEmpty { cands }).minOfOrNull { it.addr }
    }

    /** 地址 pc 落在哪一行（最后一条 addr <= pc 的记录；同一地址取后面的 view） */
    fun lineAt(pc: Long): LineRow? {
        var best: LineRow? = null
        var bestAddr = Long.MIN_VALUE
        for (r in rows) {
            if (r.addr <= pc && (r.addr > bestAddr || (r.addr == bestAddr && r.line > 0))) {
                best = r
                bestAddr = r.addr
            }
        }
        return best
    }

    /** 同一函数内、地址 >= pc 的下一行语句（地址顺序），找不到返回 null */
    fun nextRowAfter(pc: Long, maxAddr: Long): LineRow? {
        return rows.filter { it.stmt && it.addr > pc && it.addr < maxAddr }
            .minByOrNull { it.addr }
    }

    companion object {
        fun sameFile(a: String, b: String): Boolean {
            val x = a.replace('\\', '/')
            val y = b.replace('\\', '/')
            if (x == y) return true
            if (x.endsWith("/$y") || y.endsWith("/$x")) return true
            // 只给文件名（comp_dir 与工程根不同）时的兜底
            val bx = x.substringAfterLast('/')
            val by = y.substringAfterLast('/')
            return bx == by && (x.count { it == '/' } == 0 || y.count { it == '/' } == 0)
        }

        private val wsRe = Regex("\\s+")

        fun parse(text: CharSequence): LineTable = parse(text.lineSequence())

        fun parse(lines: Sequence<String>): LineTable {
            val rows = ArrayList<LineRow>()
            for (raw in lines) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("File name") || line.startsWith("Contents of") ||
                    line.contains("CU:") && line.endsWith(":")
                ) continue
                if (!line.contains("0x")) continue
                val toks = line.split(wsRe).toMutableList()
                if (toks.size < 3) continue
                var stmt = false
                if (toks.last() == "x") {
                    stmt = true
                    toks.removeAt(toks.size - 1)
                }
                if (toks.size < 3) continue
                // 可选 View 列（数字）
                if (!toks.last().startsWith("0x") && toks.last().toIntOrNull() != null) {
                    toks.removeAt(toks.size - 1)
                }
                if (toks.size < 3) continue
                val addrTok = toks.last()
                if (!addrTok.startsWith("0x", ignoreCase = true)) continue
                val addr = addrTok.substring(2).toLongOrNull(16) ?: continue
                toks.removeAt(toks.size - 1)
                val lineTok = toks.last()
                toks.removeAt(toks.size - 1)
                val lineNo = lineTok.toIntOrNull() ?: continue // '-' 结束行跳过
                if (toks.isEmpty() || lineNo <= 0) continue
                val file = toks.joinToString(" ")
                rows.add(LineRow(file, lineNo, addr, stmt))
            }
            return LineTable(rows)
        }
    }
}

// ---------------------------------------------------------------- DWARF 表达式

sealed class DwarfOp {
    data class Fbreg(val off: Int) : DwarfOp()
    data class Breg(val reg: Int, val off: Int) : DwarfOp()
    data class Reg(val reg: Int) : DwarfOp()
    data class Addr(val addr: Long) : DwarfOp()
    data class Lit(val value: Long) : DwarfOp()
    data class Const(val value: Long) : DwarfOp()
    data class PlusUconst(val value: Long) : DwarfOp()
    data object Cfa : DwarfOp()
    data object StackValue : DwarfOp()
    data object Deref : DwarfOp()
    data object Plus : DwarfOp()
    data object Minus : DwarfOp()
    data class Unknown(val raw: String) : DwarfOp()
}

object DwarfExpr {

    /** 从 readelf 的 `(DW_OP_xxx; DW_OP_yyy)` 注解里解析操作序列 */
    fun parseAnnotation(text: String): List<DwarfOp> {
        var s = text.trim()
        if (s.startsWith("(")) s = s.substring(1)
        if (s.endsWith(")")) s = s.dropLast(1)
        val ops = ArrayList<DwarfOp>()
        var depth = 0
        var start = 0
        for (i in s.indices) {
            when (s[i]) {
                '(' -> depth++
                ')' -> depth--
                ';' -> if (depth == 0) {
                    val tok = s.substring(start, i).trim()
                    if (tok.isNotEmpty()) ops.add(parseOne(tok))
                    start = i + 1
                }
            }
        }
        val tail = s.substring(start).trim()
        if (tail.isNotEmpty()) ops.add(parseOne(tail))
        return ops
    }

    private fun parseOne(tok: String): DwarfOp {
        val t = tok.trim()
        when {
            t == "DW_OP_call_frame_cfa" -> return DwarfOp.Cfa
            t == "DW_OP_stack_value" -> return DwarfOp.StackValue
            t == "DW_OP_deref" || t == "DW_OP_gnu_deref" -> return DwarfOp.Deref
            t == "DW_OP_plus" -> return DwarfOp.Plus
            t == "DW_OP_minus" -> return DwarfOp.Minus
        }
        Regex("""^DW_OP_fbreg[:\s]+(-?\d+)""").find(t)?.let {
            return DwarfOp.Fbreg(it.groupValues[1].toInt())
        }
        Regex("""^DW_OP_breg(\d+)(?:\s*\(r\d+\))?\s*(?::\s*([+-]?\d+)|([+-]\d+))?""").find(t)?.let {
            val off = (it.groupValues[2].ifEmpty { it.groupValues[3] }).ifEmpty { "0" }.toIntOrNull() ?: 0
            return DwarfOp.Breg(it.groupValues[1].toInt(), off)
        }
        Regex("""^DW_OP_regx[:\s]+(-?\d+)""").find(t)?.let {
            return DwarfOp.Reg(it.groupValues[1].toInt())
        }
        Regex("""^DW_OP_reg(\d+)""").find(t)?.let {
            return DwarfOp.Reg(it.groupValues[1].toInt())
        }
        Regex("""^DW_OP_addr[:\s]+0x([0-9a-fA-F]+)""").find(t)?.let {
            return DwarfOp.Addr(it.groupValues[1].toLong(16))
        }
        Regex("""^DW_OP_lit(\d+)""").find(t)?.let {
            return DwarfOp.Lit(it.groupValues[1].toLong())
        }
        Regex("""^DW_OP_plus_uconst[:\s]+(\d+)""").find(t)?.let {
            return DwarfOp.PlusUconst(it.groupValues[1].toLong())
        }
        Regex("""^DW_OP_const(?:[0-9]*[us]?)?[:\s]+(-?\d+)""").find(t)?.let {
            return DwarfOp.Const(it.groupValues[1].toLong())
        }
        return DwarfOp.Unknown(t)
    }
}

// ---------------------------------------------------------------- 位置列表

data class LocEntry(val start: Long, val end: Long, val expr: List<DwarfOp>)

class LocationLists(private val lists: Map<Long, List<LocEntry>>) {

    fun exprAt(listOffset: Long, pc: Long): List<DwarfOp>? {
        val list = lists[listOffset] ?: return null
        return list.firstOrNull { pc >= it.start && pc < it.end }?.expr
    }

    fun size(): Int = lists.size

    companion object {
        private val headerRe = Regex("""^\s*([0-9a-fA-F]{8,16})\s+v[0-9a-fA-F]+\s+v[0-9a-fA-F]+.*for:\s*$""")
        private val entry3Re = Regex("""^\s*([0-9a-fA-F]+)\s+([0-9a-fA-F]+)\s+([0-9a-fA-F]+)\s+\((DW_OP.*)\)\s*$""")
        private val entry2Re = Regex("""^\s*([0-9a-fA-F]+)\s+([0-9a-fA-F]+)\s+\((DW_OP.*)\)\s*$""")

        fun parse(text: CharSequence): LocationLists = parse(text.lineSequence())

        fun parse(lines: Sequence<String>): LocationLists {
            val map = HashMap<Long, MutableList<LocEntry>>()
            var pendingHeader: Long? = null
            var currentList: Long? = null
            for (raw in lines) {
                val line = raw.trimEnd()
                if (line.contains("<End of list>")) {
                    pendingHeader = null
                    currentList = null
                    continue
                }
                val h = headerRe.find(line)
                if (h != null) {
                    pendingHeader = h.groupValues[1].toLongOrNull(16)
                    continue
                }
                val e3 = entry3Re.find(line)
                if (e3 != null) {
                    val entryOff = e3.groupValues[1].toLongOrNull(16) ?: continue
                    val start = e3.groupValues[2].toLongOrNull(16) ?: continue
                    val end = e3.groupValues[3].toLongOrNull(16) ?: continue
                    val listStart = currentList ?: entryOff
                    currentList = listStart
                    map.getOrPut(listStart) { ArrayList() }
                        .add(LocEntry(start, end, DwarfExpr.parseAnnotation(e3.groupValues[4])))
                    continue
                }
                val e2 = entry2Re.find(line)
                if (e2 != null) {
                    val start = e2.groupValues[1].toLongOrNull(16) ?: continue
                    val end = e2.groupValues[2].toLongOrNull(16) ?: continue
                    val listStart = currentList ?: pendingHeader ?: continue
                    currentList = listStart
                    map.getOrPut(listStart) { ArrayList() }
                        .add(LocEntry(start, end, DwarfExpr.parseAnnotation(e2.groupValues[3])))
                    continue
                }
                // 其它（location view pair / views at 行）忽略
            }
            return LocationLists(map)
        }
    }
}

// ---------------------------------------------------------------- 栈帧（CFA）

data class CfaRow(val loc: Long, val reg: Int, val off: Long)

data class Fde(val low: Long, val high: Long, val rows: List<CfaRow>)

class FrameTable(private val fdes: List<Fde>) {

    /**
     * 按 .debug_frame 规则算 CFA。
     * DWARF 寄存器号 rN 对应 gdbstub 的 g 包字下标 N+1（word[0] 是 pc，word[1] 是 a0）。
     */
    fun cfaAt(pc: Long, regs: IntArray): Long? {
        val f = fdes.firstOrNull { pc >= it.low && pc < it.high } ?: return null
        val row = f.rows.lastOrNull { it.loc <= pc } ?: return null
        val idx = row.reg + 1
        if (idx !in regs.indices) return null
        return (regs[idx].toLong() and 0xffffffffL) + row.off
    }

    fun rangeAt(pc: Long): Pair<Long, Long>? =
        fdes.firstOrNull { pc >= it.low && pc < it.high }?.let { it.low to it.high }

    companion object {
        private val cieRe = Regex("""^([0-9a-fA-F]+)\s+[0-9a-fA-F]+\s+ffffffff\s+CIE\b""")
        private val fdeRe = Regex(
            """^([0-9a-fA-F]+)\s+[0-9a-fA-F]+\s+([0-9a-fA-F]+)\s+FDE\s+cie=([0-9a-fA-F]+)\s+pc=([0-9a-fA-F]+)\.\.([0-9a-fA-F]+)"""
        )
        private val advRe = Regex("""^DW_CFA_advance_loc\d*:.*\bto\s+([0-9a-fA-F]+)""")
        private val defCfaRe = Regex("""^DW_CFA_def_cfa:\s*r(\d+)\s+ofs\s+(-?\d+)""")
        private val defRegRe = Regex("""^DW_CFA_def_cfa_register:\s*r(\d+)""")
        private val defOffRe = Regex("""^DW_CFA_def_cfa_offset:\s*(-?\d+)""")

        fun parse(text: CharSequence): FrameTable = parse(text.lineSequence())

        fun parse(lines: Sequence<String>): FrameTable {
            data class Cie(var reg: Int = 1, var off: Long = 0)
            val cies = HashMap<Long, Cie>()
            val fdes = ArrayList<Fde>()

            var inCie = false
            var curCieRef: Cie? = null
            var cfaReg = 1
            var cfaOff = 0L
            var fdeLow = 0L
            var fdeHigh = 0L
            var fdeRows: MutableList<CfaRow>? = null
            var fdeInitReg = 1
            var fdeInitOff = 0L
            var loc = 0L

            fun flushFde() {
                val rows = fdeRows ?: return
                // 初始规则也必须作为一行（loc = fdeLow）
                val all = ArrayList<CfaRow>(rows.size + 1)
                all.add(CfaRow(fdeLow, fdeInitReg, fdeInitOff))
                all.addAll(rows)
                fdes.add(Fde(fdeLow, fdeHigh, all))
                fdeRows = null
            }

            for (raw in lines) {
                val line = raw.trim()
                if (line.isEmpty()) continue
                val cieM = cieRe.find(line)
                if (cieM != null) {
                    flushFde()
                    inCie = true
                    cfaReg = 1
                    cfaOff = 0L
                    val cie = Cie()
                    curCieRef = cie
                    cies[cieM.groupValues[1].toLongOrNull(16) ?: 0] = cie
                    continue
                }
                val fdeM = fdeRe.find(line)
                if (fdeM != null) {
                    flushFde()
                    inCie = false
                    val cieOff = fdeM.groupValues[3].toLongOrNull(16) ?: 0
                    val cie = cies[cieOff] ?: Cie()
                    fdeLow = fdeM.groupValues[4].toLongOrNull(16) ?: 0
                    fdeHigh = fdeM.groupValues[5].toLongOrNull(16) ?: 0
                    fdeInitReg = cie.reg
                    fdeInitOff = cie.off
                    cfaReg = cie.reg
                    cfaOff = cie.off
                    fdeRows = ArrayList()
                    loc = fdeLow
                    continue
                }
                val adv = advRe.find(line)
                if (adv != null) {
                    adv.groupValues[1].toLongOrNull(16)?.let { loc = it }
                    continue
                }
                val dc = defCfaRe.find(line)
                if (dc != null) {
                    cfaReg = dc.groupValues[1].toIntOrNull() ?: 1
                    cfaOff = dc.groupValues[2].toLongOrNull() ?: 0
                    if (inCie) curCieRef?.let { it.reg = cfaReg; it.off = cfaOff }
                    else fdeRows?.add(CfaRow(loc, cfaReg, cfaOff))
                    continue
                }
                val dr = defRegRe.find(line)
                if (dr != null) {
                    cfaReg = dr.groupValues[1].toIntOrNull() ?: 1
                    if (inCie) curCieRef?.let { it.reg = cfaReg }
                    else fdeRows?.add(CfaRow(loc, cfaReg, cfaOff))
                    continue
                }
                val doff = defOffRe.find(line)
                if (doff != null) {
                    cfaOff = doff.groupValues[1].toLongOrNull() ?: 0
                    if (inCie) curCieRef?.let { it.off = cfaOff }
                    else fdeRows?.add(CfaRow(loc, cfaReg, cfaOff))
                }
            }
            flushFde()
            return FrameTable(fdes)
        }
    }
}

// ---------------------------------------------------------------- DWARF info

data class DwarfMember(val name: String, val offset: Int, val typeOffset: Long)

data class DwarfType(
    val offset: Long,
    val tag: String,
    val name: String,
    val byteSize: Int,
    val encoding: String,
    val ref: Long,
    val members: List<DwarfMember>,
    val count: Int,
    val enumerators: List<Pair<String, Long>> = emptyList(),
) {
    val isStructLike: Boolean
        get() = tag == "DW_TAG_structure_type" || tag == "DW_TAG_class_type" ||
            tag == "DW_TAG_union_type" || tag == "DW_TAG_enumeration_type"
}

data class DwarfLocation(
    /** 内联位置表达式（DW_AT_location 是 exprloc） */
    val expr: List<DwarfOp>? = null,
    /** 位置列表在 .debug_loclists/.debug_loc 里的偏移 */
    val listOffset: Long? = null,
    /** 常量值（DW_AT_const_value）原始文本 */
    val constRaw: String? = null,
)

data class DwarfVar(
    val name: String,
    val typeOffset: Long,
    val location: DwarfLocation?,
    val declLine: Int,
)

data class DwarfFunc(
    val name: String,
    val low: Long,
    val high: Long,
    val frameBase: List<DwarfOp>?,
    val vars: List<DwarfVar>,
    val declLine: Int,
)

class DwarfInfo(
    val funcs: List<DwarfFunc>,
    val types: Map<Long, DwarfType>,
) {
    private val sortedFuncs = funcs.sortedBy { it.low }

    fun funcAt(addr: Long): DwarfFunc? =
        sortedFuncs.firstOrNull { addr >= it.low && addr < it.high }

    fun typeAt(offset: Long): DwarfType? = types[offset]
}

object DwarfInfoParser {

    private class Die(
        val offset: Long,
        val tag: String,
        val depth: Int,
        val attrs: MutableMap<String, String> = LinkedHashMap(),
        val children: MutableList<Die> = ArrayList(),
    )

    private val dieRe = Regex("""^\s*<(\d+)><([0-9a-fA-F]+)>:\s+Abbrev Number:\s+\d+(?:\s+\((DW_TAG_\w+)\))?""")
    private val attrRe = Regex("""^\s*<[0-9a-fA-F]+>\s+DW_AT_([a-z0-9_]+)\s*:\s*(.*)$""")

    fun parse(text: CharSequence): DwarfInfo = parse(text.lineSequence())

    fun parse(lines: Sequence<String>): DwarfInfo {
        val root = Die(-1, "root", -1)
        val stack = ArrayDeque<Die>()
        stack.addLast(root)
        for (raw in lines) {
            val line = raw.trimEnd()
            if (line.isEmpty()) continue
            val dm = dieRe.find(line)
            if (dm != null) {
                val depth = dm.groupValues[1].toIntOrNull() ?: 0
                val tag = dm.groupValues[3]
                if (tag.isEmpty()) continue
                val die = Die(dm.groupValues[2].toLongOrNull(16) ?: 0, tag, depth)
                while (stack.size > 1 && stack.last().depth >= depth) stack.removeLast()
                stack.last().children.add(die)
                stack.addLast(die)
                continue
            }
            val am = attrRe.find(line)
            if (am != null && stack.size > 1) {
                val name = am.groupValues[1]
                // readelf 的 location 注解会带括号，把行尾空白修掉即可
                if (!stack.last().attrs.containsKey(name)) {
                    stack.last().attrs[name] = am.groupValues[2].trim()
                } else {
                    // 极少数 DIE 会重复属性（如 abstract_origin 覆盖），保留第一个有效值
                }
            }
        }

        val funcs = ArrayList<DwarfFunc>()
        val types = HashMap<Long, DwarfType>()

        fun attrName(attrs: Map<String, String>): String? {
            val raw = attrs["name"] ?: return null
            val idx = raw.indexOf("): ")
            return if (raw.startsWith("(indirect") && idx >= 0) raw.substring(idx + 3).trim() else raw.trim()
        }

        fun typeRef(raw: String?): Long {
            if (raw == null) return 0
            Regex("""<0x([0-9a-fA-F]+)>""").find(raw)?.let {
                return it.groupValues[1].toLongOrNull(16) ?: 0
            }
            Regex("""0x([0-9a-fA-F]+)""").find(raw)?.let {
                return it.groupValues[1].toLongOrNull(16) ?: 0
            }
            return 0
        }

        fun firstInt(raw: String?): Long? {
            if (raw == null) return null
            val m = Regex("""(-?0x[0-9a-fA-F]+|-?\d+)""").find(raw) ?: return null
            val tok = m.groupValues[1]
            return if (tok.startsWith("0x") || tok.startsWith("-0x")) {
                val neg = tok.startsWith("-")
                val v = tok.removePrefix("-").removePrefix("0x").toLongOrNull(16)
                if (neg) v?.let { -it } else v
            } else tok.toLongOrNull()
        }

        fun parseLocation(attrs: Map<String, String>): DwarfLocation? {
            attrs["const_value"]?.let { cv ->
                if (attrs["location"] == null) return DwarfLocation(constRaw = cv)
            }
            val raw = attrs["location"] ?: return null
            if (raw.contains("location list", ignoreCase = true)) {
                val m = Regex("""^(0x[0-9a-fA-F]+)""").find(raw)
                val off = m?.groupValues?.get(1)?.removePrefix("0x")?.toLongOrNull(16) ?: return null
                return DwarfLocation(listOffset = off)
            }
            val lp = raw.indexOf("(DW_OP")
            if (lp >= 0) {
                val rp = raw.lastIndexOf(')')
                val ann = if (rp > lp) raw.substring(lp, rp + 1) else raw.substring(lp)
                return DwarfLocation(expr = DwarfExpr.parseAnnotation(ann))
            }
            return null
        }

        fun collectVars(die: Die, out: MutableList<DwarfVar>) {
            for (c in die.children) {
                when (c.tag) {
                    "DW_TAG_variable", "DW_TAG_formal_parameter" -> {
                        if (c.attrs["declaration"] == "1") continue
                        val name = attrName(c.attrs) ?: continue
                        val declLine = firstInt(c.attrs["decl_line"])?.toInt() ?: 0
                        out.add(
                            DwarfVar(
                                name = name,
                                typeOffset = typeRef(c.attrs["type"]),
                                location = parseLocation(c.attrs),
                                declLine = declLine,
                            )
                        )
                    }
                    "DW_TAG_subprogram", "DW_TAG_inlined_subroutine" -> {
                        // 嵌套函数/内联实例的变量不在当前帧里
                    }
                    else -> collectVars(c, out)
                }
            }
        }

        fun parseFrameBase(attrs: Map<String, String>): List<DwarfOp>? {
            val raw = attrs["frame_base"] ?: return null
            val lp = raw.indexOf("(DW_OP")
            if (lp < 0) return null
            val rp = raw.lastIndexOf(')')
            return DwarfExpr.parseAnnotation(if (rp > lp) raw.substring(lp, rp + 1) else raw.substring(lp))
        }

        fun walk(die: Die) {
            for (c in die.children) {
                if (c.tag == "DW_TAG_subprogram") {
                    val low = firstInt(c.attrs["low_pc"])
                    val highRaw = firstInt(c.attrs["high_pc"])
                    if (low != null && highRaw != null) {
                        // DWARF4+ high_pc 常是长度（无 0x 前缀且远小于 low_pc）
                        val high = if (highRaw <= low) low + highRaw else highRaw
                        if (high > low) {
                            val vars = ArrayList<DwarfVar>()
                            collectVars(c, vars)
                            funcs.add(
                                DwarfFunc(
                                    name = attrName(c.attrs) ?: "?",
                                    low = low,
                                    high = high,
                                    frameBase = parseFrameBase(c.attrs),
                                    vars = vars,
                                    declLine = firstInt(c.attrs["decl_line"])?.toInt() ?: 0,
                                )
                            )
                        }
                    }
                    walk(c)
                    continue
                }
                val tag = c.tag
                if (tag in TYPE_TAGS) {
                    val members = ArrayList<DwarfMember>()
                    val enumerators = ArrayList<Pair<String, Long>>()
                    var count = 0
                    for (k in c.children) {
                        when (k.tag) {
                            "DW_TAG_member" -> {
                                val off = parseMemberOffset(k.attrs["data_member_location"])
                                members.add(
                                    DwarfMember(
                                        name = attrName(k.attrs) ?: "?",
                                        offset = off,
                                        typeOffset = typeRef(k.attrs["type"]),
                                    )
                                )
                            }
                            "DW_TAG_subrange_type" -> {
                                val cnt = firstInt(k.attrs["count"])
                                val ub = firstInt(k.attrs["upper_bound"])
                                count = when {
                                    cnt != null && cnt > 0 -> cnt.toInt()
                                    ub != null && ub >= 0 -> (ub + 1).toInt()
                                    else -> 0
                                }
                            }
                            "DW_TAG_enumerator" -> {
                                val en = attrName(k.attrs)
                                val ev = firstInt(k.attrs["const_value"])
                                if (en != null && ev != null) enumerators.add(en to ev)
                            }
                        }
                    }
                    types[c.offset] = DwarfType(
                        offset = c.offset,
                        tag = tag,
                        name = attrName(c.attrs) ?: "",
                        byteSize = firstInt(c.attrs["byte_size"])?.toInt() ?: 0,
                        encoding = encodingOf(c.attrs["encoding"]),
                        ref = typeRef(c.attrs["type"]),
                        members = members,
                        count = count,
                        enumerators = enumerators,
                    )
                }
                walk(c)
            }
        }

        walk(root)
        return DwarfInfo(funcs, types)
    }

    private val TYPE_TAGS = setOf(
        "DW_TAG_base_type", "DW_TAG_structure_type", "DW_TAG_class_type", "DW_TAG_union_type",
        "DW_TAG_enumeration_type", "DW_TAG_typedef", "DW_TAG_const_type", "DW_TAG_volatile_type",
        "DW_TAG_restrict_type", "DW_TAG_atomic_type", "DW_TAG_pointer_type", "DW_TAG_reference_type",
        "DW_TAG_array_type", "DW_TAG_subroutine_type",
    )

    private fun encodingOf(raw: String?): String {
        if (raw == null) return ""
        val lp = raw.indexOf('(')
        val rp = raw.lastIndexOf(')')
        return if (lp >= 0 && rp > lp) raw.substring(lp + 1, rp).trim().lowercase() else raw.lowercase()
    }

    private fun parseMemberOffset(raw: String?): Int {
        if (raw == null) return 0
        val t = raw.trim()
        Regex("""DW_OP_plus_uconst:\s*(\d+)""").find(t)?.let { return it.groupValues[1].toInt() }
        Regex("""^(-?\d+)""").find(t)?.let { return it.groupValues[1].toIntOrNull() ?: 0 }
        Regex("""0x([0-9a-fA-F]+)""").find(t)?.let { return it.groupValues[1].toLongOrNull(16)?.toInt() ?: 0 }
        return 0
    }
}

/** addr2line 输出的源码位置 */
data class AddrLocation(val func: String?, val file: String?, val line: Int) {
    val hasSource: Boolean get() = !file.isNullOrBlank() && line > 0

    companion object {
        /** 解析 `addr2line -f -C -e elf addr` 的两行输出（可能带 discriminator 后缀） */
        fun parse(text: String): AddrLocation? {
            val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.size < 2) return null
            val func = lines[0].takeIf { it != "??" && it != "???" }
            val loc = lines[1]
            val m = Regex("""^(.*?):(\d+)(?:\s+\(discriminator\s+\d+\))?$""").find(loc) ?: return null
            val file = m.groupValues[1].trim()
            val line = m.groupValues[2].toIntOrNull() ?: 0
            if (file.isEmpty() || file.startsWith("??")) return AddrLocation(func, null, 0)
            return AddrLocation(func, file, line)
        }
    }
}
