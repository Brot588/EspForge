package com.espforge.ide.run

/**
 * DWARF 变量取值与格式化（纯 Kotlin，可单测）。
 *
 * 输入：DwarfInfo（类型/函数）+ LocationLists + FrameTable + 当前寄存器 + 读内存回调。
 * 只实现 C 变量最常见的子集：fbreg / breg / reg / addr / lit / const / plus / stack_value /
 * deref / plus_uconst，以及 typedef/const/volatile/指针/数组/结构体/枚举。
 */

sealed class ValueRef {
    data class InMemory(val addr: Long) : ValueRef()
    data class InRegister(val value: Long) : ValueRef()
    data class Constant(val value: Long) : ValueRef()
    data object Unavailable : ValueRef()
}

class DwarfValues(
    private val info: DwarfInfo,
    private val locLists: LocationLists,
    private val frames: FrameTable,
) {

    /** 取当前函数的所有局部变量/形参并格式化。返回 (名字, 显示值)。 */
    fun variables(
        func: DwarfFunc,
        pc: Long,
        regs: IntArray,
        readMem: (Long, Int) -> ByteArray?,
    ): List<Pair<String, String>> {
        val cfa = frames.cfaAt(pc, regs) ?: 0L
        val frameBase = evalFrameBase(func.frameBase, cfa, regs, readMem)
        val out = ArrayList<Pair<String, String>>()
        for (v in func.vars) {
            val text = try {
                formatVariable(v, pc, regs, cfa, frameBase, readMem)
            } catch (_: Throwable) {
                "<无法读取>"
            }
            out.add(v.name to text)
        }
        return out
    }

    private fun formatVariable(
        v: DwarfVar,
        pc: Long,
        regs: IntArray,
        cfa: Long,
        frameBase: Long?,
        readMem: (Long, Int) -> ByteArray?,
    ): String {
        val loc = v.location ?: return "<已优化>"
        val ops: List<DwarfOp> = when {
            loc.expr != null -> loc.expr
            loc.listOffset != null -> locLists.exprAt(loc.listOffset, pc)
                ?: return "<当前 PC 无位置>"
            loc.constRaw != null -> {
                val n = parseConstText(loc.constRaw) ?: return "<已优化>"
                return formatValue(v.typeOffset, ValueRef.Constant(n), 0, readMem)
            }
            else -> return "<已优化>"
        }

        val ref = evalExpr(ops, cfa, frameBase, regs, readMem)
        if (ref === ValueRef.Unavailable) return "<无法计算>"
        return formatValue(v.typeOffset, ref, 0, readMem)
    }

    private fun parseConstText(raw: String): Long? {
        var t = raw.trim().substringBefore(' ')
        val neg = t.startsWith("-")
        if (neg) t = t.substring(1)
        val v = if (t.startsWith("0x", ignoreCase = true)) t.substring(2).toLongOrNull(16) else t.toLongOrNull()
        return if (v == null) null else if (neg) -v else v
    }

    private fun regOf(regs: IntArray, dwarfReg: Int): Long {
        // gdbstub g 包：word[0]=pc，word[1]=a0 …；DWARF 的 rN 就是 aN
        val idx = dwarfReg + 1
        return if (idx in regs.indices) regs[idx].toLong() and 0xffffffffL else 0L
    }

    private fun evalFrameBase(
        expr: List<DwarfOp>?,
        cfa: Long,
        regs: IntArray,
        readMem: (Long, Int) -> ByteArray?,
    ): Long? {
        val ops = expr ?: return cfa
        if (ops.size == 1) {
            return when (val op = ops[0]) {
                is DwarfOp.Cfa -> cfa
                is DwarfOp.Reg -> regOf(regs, op.reg)
                is DwarfOp.Breg -> regOf(regs, op.reg) + op.off
                else -> null
            }
        }
        val r = evalExpr(ops, cfa, null, regs, readMem)
        return when (r) {
            is ValueRef.InMemory -> r.addr
            is ValueRef.InRegister -> r.value
            is ValueRef.Constant -> r.value
            else -> null
        }
    }

    private fun evalExpr(
        ops: List<DwarfOp>,
        cfa: Long,
        frameBase: Long?,
        regs: IntArray,
        readMem: (Long, Int) -> ByteArray?,
    ): ValueRef {
        val stack = ArrayList<Long>()
        var regResult: Int? = null
        var stackValue = false

        fun pop(): Long = if (stack.isNotEmpty()) stack.removeAt(stack.size - 1) else 0L

        for (op in ops) {
            when (op) {
                is DwarfOp.Cfa -> stack.add(cfa)
                is DwarfOp.Fbreg -> {
                    val fb = frameBase ?: return ValueRef.Unavailable
                    stack.add(fb + op.off)
                }
                is DwarfOp.Breg -> stack.add(regOf(regs, op.reg) + op.off)
                is DwarfOp.Reg -> regResult = op.reg
                is DwarfOp.Addr -> stack.add(op.addr)
                is DwarfOp.Lit -> stack.add(op.value)
                is DwarfOp.Const -> stack.add(op.value)
                is DwarfOp.PlusUconst -> {
                    if (stack.isEmpty()) return ValueRef.Unavailable
                    stack[stack.size - 1] = stack[stack.size - 1] + op.value
                }
                is DwarfOp.Deref -> {
                    if (stack.isEmpty()) return ValueRef.Unavailable
                    val addr = pop()
                    val b = readMem(addr, 4) ?: return ValueRef.Unavailable
                    if (b.size < 4) return ValueRef.Unavailable
                    stack.add(leUnsigned(b, 4))
                }
                is DwarfOp.Plus -> {
                    if (stack.size < 2) return ValueRef.Unavailable
                    val b = pop()
                    val a = pop()
                    stack.add(a + b)
                }
                is DwarfOp.Minus -> {
                    if (stack.size < 2) return ValueRef.Unavailable
                    val b = pop()
                    val a = pop()
                    stack.add(a - b)
                }
                is DwarfOp.StackValue -> stackValue = true
                is DwarfOp.Unknown -> return ValueRef.Unavailable
            }
        }
        if (stackValue) {
            if (stack.isEmpty()) return ValueRef.Unavailable
            return ValueRef.Constant(stack.last())
        }
        if (regResult != null && stack.isEmpty()) {
            return ValueRef.InRegister(regOf(regs, regResult))
        }
        if (stack.isEmpty()) return ValueRef.Unavailable
        return ValueRef.InMemory(stack.last())
    }

    // ------------------------------------------------------------ 按类型格式化

    private fun resolve(typeOffset: Long): DwarfType? {
        var off = typeOffset
        var guard = 0
        while (guard++ < 24) {
            val t = info.typeAt(off) ?: return null
            if (t.tag == "DW_TAG_typedef" || t.tag == "DW_TAG_const_type" ||
                t.tag == "DW_TAG_volatile_type" || t.tag == "DW_TAG_restrict_type" ||
                t.tag == "DW_TAG_atomic_type"
            ) {
                if (t.ref == 0L) return t
                off = t.ref
                continue
            }
            return t
        }
        return null
    }

    private fun readMemAt(
        ref: ValueRef,
        size: Int,
        readMem: (Long, Int) -> ByteArray?,
    ): ByteArray? {
        return when (ref) {
            is ValueRef.InMemory -> readMem(ref.addr, size)
            is ValueRef.InRegister -> leBytesOf(ref.value, size)
            is ValueRef.Constant -> leBytesOf(ref.value, size)
            else -> null
        }
    }

    private fun leBytesOf(value: Long, size: Int): ByteArray {
        val out = ByteArray(size)
        for (i in 0 until size) out[i] = ((value ushr (8 * i)) and 0xff).toByte()
        return out
    }

    private fun leUnsigned(b: ByteArray, n: Int): Long {
        var v = 0L
        for (i in 0 until minOf(n, b.size)) v = v or ((b[i].toLong() and 0xff) shl (8 * i))
        return v
    }

    private fun signedOf(v: Long, size: Int): Long {
        return when (size) {
            1 -> v.toByte().toLong()
            2 -> v.toShort().toLong()
            4 -> v.toInt().toLong()
            else -> v
        }
    }

    private fun unsignedOf(v: Long, size: Int): String {
        return when (size) {
            1 -> (v and 0xffL).toString()
            2 -> (v and 0xffffL).toString()
            4 -> (v and 0xffffffffL).toString()
            else -> java.lang.Long.toUnsignedString(v)
        }
    }

    private fun hexBytes(b: ByteArray): String =
        b.joinToString(" ") { "%02x".format(it.toInt() and 0xff) }

    fun formatValue(
        typeOffset: Long,
        ref: ValueRef,
        depth: Int,
        readMem: (Long, Int) -> ByteArray?,
    ): String {
        if (ref === ValueRef.Unavailable) return "<无法计算>"
        val t = resolve(typeOffset)
        if (t == null) {
            val b = readMemAt(ref, 4, readMem) ?: return "<无法读取>"
            return "0x" + b.reversed().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }
        when (t.tag) {
            "DW_TAG_base_type" -> {
                val size = t.byteSize.coerceIn(1, 8)
                val bytes = readMemAt(ref, size, readMem) ?: return "<无法读取>"
                if (bytes.size < size) return "<读取失败>"
                val v = leUnsigned(bytes, size)
                val enc = t.encoding
                return when {
                    enc.contains("float") -> when (size) {
                        4 -> java.lang.Float.intBitsToFloat(v.toInt()).toString()
                        8 -> java.lang.Double.longBitsToDouble(v).toString()
                        else -> v.toString()
                    }
                    enc.contains("boolean") -> if (v != 0L) "true" else "false"
                    enc.contains("unsigned") -> unsignedOf(v, size)
                    enc.contains("signed") || enc.contains("enum") -> signedOf(v, size).toString()
                    else -> signedOf(v, size).toString()
                }
            }
            "DW_TAG_pointer_type", "DW_TAG_reference_type", "DW_TAG_rvalue_reference_type" -> {
                val bytes = readMemAt(ref, 4, readMem) ?: return "<无法读取>"
                if (bytes.size < 4) return "<读取失败>"
                val addr = leUnsigned(bytes, 4)
                if (addr == 0L) return "0x00000000 (NULL)"
                val pt = if (t.ref != 0L) resolve(t.ref) else null
                val isChar = pt?.tag == "DW_TAG_base_type" && pt.byteSize == 1 && pt.encoding.contains("char")
                if (isChar && depth < 4) {
                    val raw = readMem(addr, 48) ?: ByteArray(0)
                    val sb = StringBuilder()
                    for (b in raw) {
                        val c = b.toInt() and 0xff
                        if (c == 0) break
                        sb.append(if (c in 32..126) c.toChar() else '.')
                        if (sb.length >= 40) {
                            sb.append('…')
                            break
                        }
                    }
                    return "0x%08x \"%s\"".format(addr, sb)
                }
                return "0x%08x".format(addr)
            }
            "DW_TAG_array_type" -> {
                val base = if (t.ref != 0L) resolve(t.ref) else null
                val count = t.count
                val elemSize = base?.byteSize ?: 0
                if (ref !is ValueRef.InMemory) return "<无法读取>"
                if (count <= 0) return "[]"
                val isChar = base?.tag == "DW_TAG_base_type" && base.byteSize == 1 &&
                    base.encoding.contains("char")
                if (isChar) {
                    val raw = readMem(ref.addr, minOf(count, 64)) ?: ByteArray(0)
                    val sb = StringBuilder()
                    for (b in raw) {
                        val c = b.toInt() and 0xff
                        if (c == 0) break
                        sb.append(
                            when {
                                c == '\n'.code -> "\\n"
                                c == '\r'.code -> "\\r"
                                c == '\t'.code -> "\\t"
                                c == '"'.code -> "\\\""
                                c in 32..126 -> c.toChar()
                                else -> '.'
                            }
                        )
                    }
                    return "\"$sb\""
                }
                if (elemSize <= 0) return formatHex(ref, t.byteSize, readMem)
                if (depth >= 3) return "[…]"
                val shown = minOf(count, 12)
                val parts = ArrayList<String>(shown + 1)
                for (i in 0 until shown) {
                    val mem = (readMem(ref.addr + i.toLong() * elemSize, elemSize) ?: ByteArray(0))
                    if (mem.size < elemSize) break
                    parts.add(formatValue(t.ref, ValueRef.InMemory(ref.addr + i.toLong() * elemSize), depth + 1, readMem))
                }
                if (count > shown) parts.add("…")
                return "[" + parts.joinToString(", ") + "]"
            }
            "DW_TAG_structure_type", "DW_TAG_class_type", "DW_TAG_union_type" -> {
                if (t.members.isEmpty() || ref !is ValueRef.InMemory) return formatHex(ref, t.byteSize, readMem)
                if (depth >= 3) return "{…}"
                val parts = ArrayList<String>()
                for (m in t.members.take(16)) {
                    val mv = ValueRef.InMemory(ref.addr + m.offset)
                    val text = formatValue(m.typeOffset, mv, depth + 1, readMem)
                    parts.add("${m.name} = $text")
                }
                return parts.joinToString(", ", "{ ", " }")
            }
            "DW_TAG_enumeration_type" -> {
                val size = t.byteSize.coerceIn(1, 4)
                val bytes = readMemAt(ref, size, readMem) ?: return "<无法读取>"
                if (bytes.size < size) return "<读取失败>"
                val v = leUnsigned(bytes, size)
                val signedV = signedOf(v, size)
                val name = t.enumerators.firstOrNull { it.second == signedV || (it.second and 0xffffffffL) == v }?.first
                return if (name != null) "$name ($signedV)" else signedV.toString()
            }
            "DW_TAG_subroutine_type" -> return "<函数>"
            else -> return formatHex(ref, t.byteSize, readMem)
        }
    }

    private fun formatHex(ref: ValueRef, size: Int, readMem: (Long, Int) -> ByteArray?): String {
        val n = if (size > 0 && size <= 16) size else 4
        val b = readMemAt(ref, n, readMem) ?: return "<无法读取>"
        return "0x" + b.reversed().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
