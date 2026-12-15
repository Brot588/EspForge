package com.espforge.ide.run

/** 调试器需要的 ELF 查询能力（真机是 [ElfDebugInfo]，单测里用假实现） */
interface DebugElf {
    fun prepare(onProgress: (String) -> Unit = {})
    fun addressOfLine(relPath: String, line: Int): Long?
    fun lineKeyAt(pc: Long): Pair<String, Int>?
    fun symbolize(pc: Long): ElfDebugInfo.SourcePos?
    fun variablesAt(pc: Long, regs: IntArray, readMem: (Long, Int) -> ByteArray?): List<Pair<String, String>>
    fun callReturnAddress(pc: Long): Long?

    /** addr 是否紧跟在一条 call 指令之后（用来校验 a0 算出来的返回地址是否可信） */
    fun isAfterCall(addr: Long): Boolean = false
}

/** 编辑器里的一行断点（relPath 是工程相对路径，如 main/main.c） */
data class BreakpointSpec(val file: String, val line: Int) {
    fun short(): String = "${file.substringAfterLast('/')}:$line"
}

/** 一次断点同步的结果：哪些生效、哪些行没有代码、哪些超过硬件槽位 */
data class BreakpointSync(
    val activeAddrs: List<Long> = emptyList(),
    val unresolved: List<BreakpointSpec> = emptyList(),
    val overflow: List<BreakpointSpec> = emptyList(),
    val error: String? = null,
)

/** 目标停下来时的一次快照 */
data class PauseInfo(
    val pc: Long,
    val regs: IntArray,
    val reason: String,
    val func: String?,
    /** 工程相对路径（解析不到时是编译器记录的原始路径） */
    val relPath: String?,
    val absPath: String?,
    val line: Int,
    val vars: List<Pair<String, String>>,
    val signal: Int,
    /** 变量/符号读取过程中的非致命提示 */
    val note: String? = null,
) {
    val hasSource: Boolean get() = !relPath.isNullOrBlank() && line > 0
}

interface DebugListener {
    /** gdbstub 转发出来的目标 stdout/stderr（$O 包） */
    fun onTargetOutput(text: String)
}

/**
 * 串口 gdbstub 断点调试会话。
 *
 * 所有方法都假定在同一个工作线程上串行调用（interrupt 除外，它可以从 UI 线程发 Ctrl+C）。
 * 设计对照 ESP-IDF 5.2.5 的 esp_gdbstub：
 *  - 进入：串口写 0x03（Ctrl+C）→ 收到 $T00000005#..；
 *  - 断点：Z0/z0 硬件断点，ESP32/ESP32-S3 只有 2 个槽；
 *  - 单步：s 一次只走一条指令（gdbstub 没有 vCont;s / next），
 *    「单步跳过」由客户端循环单步 + 在 call 指令后用临时断点跳过函数实现；
 *  - 脱离：先清掉所有硬件断点再发 k（gdbstub 的 k 不会帮你清断点）。
 */
class EspDebugger(
    private val io: RspIo,
    private val elf: DebugElf,
    private val listener: DebugListener = object : DebugListener {
        override fun onTargetOutput(text: String) {}
    },
    private val isDetachRequested: () -> Boolean = { false },
) {

    companion object {
        /** ESP32 / ESP32-S3 的 SOC_CPU_BREAKPOINTS_NUM */
        const val MAX_BREAKPOINTS = 2
    }

    val client = GdbClient(io) { text -> listener.onTargetOutput(text) }

    @Volatile
    var attached: Boolean = false
        private set

    /** 当前下在目标上的硬件断点地址（不含临时断点） */
    val hwBreakpoints = LinkedHashSet<Long>()

    // ------------------------------------------------------------ 进入 / 脱离

    /**
     * 发 Ctrl+C 让目标进入 gdbstub。固件没开 CONFIG_ESP_SYSTEM_GDBSTUB_RUNTIME、
     * 或者控制台走的是 S3 原生 USB-Serial/JTAG 时不会响应，重试几次后返回 false。
     */
    fun attach(attempts: Int = 3, perAttemptMs: Int = 2200): Boolean {
        if (attached) return true
        for (i in 0 until attempts) {
            if (isDetachRequested()) return false
            try {
                client.interrupt()
                client.waitForStop(perAttemptMs) { isDetachRequested() }
                attached = true
                return true
            } catch (_: RspCancelledException) {
                return false
            } catch (_: RspTimeoutException) {
                // 目标可能已经停在 gdbstub 里（上次调试被强杀、板子 panic 进了 gdbstub），
                // 这时 Ctrl+C 不会被当成 UART 中断。先用 `?` 探测，能回停止包就直接接管。
                try {
                    if (client.probeAttached(800)) {
                        attached = true
                        return true
                    }
                } catch (_: RspCancelledException) {
                    return false
                } catch (_: Throwable) {
                }
                // 否则目标还在运行：发 k 保险，再重新 Ctrl+C 进入。
                try {
                    client.detach()
                } catch (_: Throwable) {
                }
                try {
                    Thread.sleep(180)
                } catch (_: InterruptedException) {
                }
            }
        }
        return false
    }

    /** 清掉目标上所有硬件断点后脱离（目标恢复运行） */
    fun detach() {
        if (!attached) return
        val addrs = hwBreakpoints.toList()
        hwBreakpoints.clear()
        for (a in addrs) {
            try {
                client.clearBreakpoint(a)
            } catch (_: Throwable) {
            }
        }
        try {
            client.detach()
        } catch (_: Throwable) {
        }
        attached = false
    }

    /** 从别的线程打断正在运行的目标（串口写 Ctrl+C） */
    fun interrupt() {
        try {
            client.interrupt()
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------ 断点同步

    /**
     * 把编辑器里的断点列表同步到目标硬件断点。
     * 只有 2 个槽位：超出部分放进 overflow，行里没有可执行代码的放进 unresolved。
     */
    fun syncBreakpoints(specs: List<BreakpointSpec>): BreakpointSync {
        val unresolved = ArrayList<BreakpointSpec>()
        val overflow = ArrayList<BreakpointSpec>()
        val chosen = LinkedHashMap<Long, BreakpointSpec>()
        for (sp in specs) {
            val addr = try {
                elf.addressOfLine(sp.file, sp.line)
            } catch (_: Throwable) {
                null
            }
            if (addr == null) {
                unresolved.add(sp)
                continue
            }
            if (chosen.containsKey(addr)) continue
            if (chosen.size >= MAX_BREAKPOINTS) {
                overflow.add(sp)
                continue
            }
            chosen[addr] = sp
        }

        // 先摘掉旧的，再下新的（地址不变也重下一遍，逻辑简单且幂等）
        for (a in hwBreakpoints.toList()) {
            try {
                client.clearBreakpoint(a)
            } catch (_: Throwable) {
            }
        }
        hwBreakpoints.clear()

        var err: String? = null
        val active = ArrayList<Long>()
        for (addr in chosen.keys) {
            val reply = try {
                client.setBreakpoint(addr)
            } catch (t: Throwable) {
                err = t.message ?: "设置断点失败"
                continue
            }
            if (reply == "OK") {
                hwBreakpoints.add(addr)
                active.add(addr)
            } else {
                // E02 = 槽位满（正常不会走到，前面已经限了 2 个）
                overflow.add(chosen[addr]!!)
            }
        }
        if (!attached) err = err ?: "调试会话已断开"
        return BreakpointSync(active, unresolved, overflow, err)
    }

    // ------------------------------------------------------------ 执行控制

    private fun pcOf(regs: IntArray): Long = regs[0].toLong() and 0xffffffffL

    private fun rawWaitStop(): RspStop = client.waitForStop(cancel = isDetachRequested)

    private fun isStop(stop: RspStop): Boolean = stop.raw.startsWith("T") || stop.raw.startsWith("S")

    private fun lineChanged(start: Pair<String, Int>?, pc: Long): Boolean {
        val now = elf.lineKeyAt(pc)
        if (start == null) return now != null
        if (now == null) return false
        // 只比行号+文件；文件名可能一边是绝对路径一边是相对路径
        if (now.second != start.second) return true
        val a = now.first.replace('\\', '/')
        val b = start.first.replace('\\', '/')
        return !(a == b || a.endsWith("/$b") || b.endsWith("/$a"))
    }

    private fun buildPause(
        regs: IntArray,
        pc: Long,
        reason: String,
        signal: Int,
    ): PauseInfo {
        var note: String? = null
        var pos: ElfDebugInfo.SourcePos? = null
        try {
            pos = elf.symbolize(pc)
        } catch (t: Throwable) {
            note = "addr2line 失败：${t.message ?: "未知错误"}"
        }
        var vars: List<Pair<String, String>> = emptyList()
        try {
            vars = elf.variablesAt(pc, regs) { addr, len ->
                client.readMemoryChunked(addr, len).takeIf { it.isNotEmpty() }
            }
        } catch (t: Throwable) {
            note = (note?.plus("；") ?: "") + "变量读取失败：${t.message ?: "未知错误"}"
        }
        if (pos == null) {
            val key = try {
                elf.lineKeyAt(pc)
            } catch (_: Throwable) {
                null
            }
            return PauseInfo(
                pc = pc,
                regs = regs,
                reason = reason,
                func = null,
                relPath = key?.first,
                absPath = null,
                line = key?.second ?: 0,
                vars = vars,
                signal = signal,
                note = note,
            )
        }
        return PauseInfo(
            pc = pc,
            regs = regs,
            reason = reason,
            func = pos.func,
            relPath = pos.relPath,
            absPath = pos.file.absolutePath,
            line = pos.line,
            vars = vars,
            signal = signal,
            note = note,
        )
    }

    /** 刚 attach 完，读一次当前停下的位置 */
    fun pauseNow(): PauseInfo {
        val regs = client.readRegisters()
        val pc = pcOf(regs)
        val reason = if (pc in hwBreakpoints) "断点" else "已暂停"
        return buildPause(regs, pc, reason, 5)
    }

    /**
     * 暂停点正好压在硬件断点上时，直接 c/s 会再次触发同一个断点（Xtensa 硬件断点在
     * 指令执行前命中）。像 GDB 一样先摘掉该断点、单步过这条指令、再把它下回去。
     * 返回越过断点后的寄存器快照；用户取消返回 null。
     */
    private fun stepOffCurrentBreakpoints(): IntArray? {
        var regs = client.readRegisters()
        var pc = pcOf(regs)
        var guard = 0
        while (pc in hwBreakpoints && guard++ < 4) {
            val bp = pc
            try {
                client.clearBreakpoint(bp)
            } catch (_: Throwable) {
            }
            client.stepInstruction()
            val stop = try {
                rawWaitStop()
            } catch (_: RspCancelledException) {
                try {
                    client.setBreakpoint(bp)
                } catch (_: Throwable) {
                }
                return null
            }
            try {
                client.setBreakpoint(bp)
            } catch (_: Throwable) {
            }
            if (isDetachRequested()) return null
            if (!isStop(stop)) break
            regs = client.readRegisters()
            pc = pcOf(regs)
        }
        return regs
    }

    /** 继续运行，直到命中下一个断点或用户暂停。返回 null 表示用户要求结束调试。 */
    fun continueAndWait(): PauseInfo? {
        stepOffCurrentBreakpoints() ?: return null
        if (isDetachRequested()) return null
        client.continueExecution()
        val stop = try {
            rawWaitStop()
        } catch (_: RspCancelledException) {
            return null
        }
        if (isDetachRequested()) return null
        val regs = client.readRegisters()
        val pc = pcOf(regs)
        val reason = when {
            pc in hwBreakpoints -> "断点"
            !isStop(stop) -> "目标已退出"
            else -> "已暂停"
        }
        return buildPause(regs, pc, reason, stop.signal)
    }

    /** 汇编级单步一条指令 */
    fun stepInstructionAndWait(): PauseInfo? {
        client.stepInstruction()
        val stop = try {
            rawWaitStop()
        } catch (_: RspCancelledException) {
            return null
        }
        if (isDetachRequested()) return null
        val regs = client.readRegisters()
        return buildPause(regs, pcOf(regs), if (isStop(stop)) "单步" else "目标已退出", stop.signal)
    }

    /**
     * 单步进入：反复单步到源码行发生变化（进入被调函数则停在函数第一行）。
     * gdbstub 没有行级单步，只能客户端自己走指令。
     */
    fun stepIntoAndWait(maxSteps: Int = 600): PauseInfo? {
        val regs0 = client.readRegisters()
        val startKey = elf.lineKeyAt(pcOf(regs0))
        var regs = stepOffCurrentBreakpoints() ?: return null
        var pc = pcOf(regs)
        if (isDetachRequested()) return null
        if (lineChanged(startKey, pc)) return buildPause(regs, pc, "单步", 5)
        var steps = 0
        while (steps < maxSteps) {
            if (isDetachRequested()) return null
            client.stepInstruction()
            val stop = try {
                rawWaitStop()
            } catch (_: RspCancelledException) {
                return null
            }
            if (isDetachRequested()) return null
            regs = client.readRegisters()
            pc = pcOf(regs)
            steps++
            if (!isStop(stop)) break
            if (lineChanged(startKey, pc)) break
        }
        return buildPause(regs, pc, if (steps > 0) "单步" else "已暂停", 5)
    }

    /**
     * 单步跳过（不进入函数）：
     * 逐指令单步；遇到 call 就在返回地址下临时硬件断点后 continue，回到本行继续走，
     * 直到源码行变化。硬件槽位满了（用户已设 2 个断点）就退回逐指令跨过 call。
     */
    fun stepOverAndWait(maxSteps: Int = 600): PauseInfo? {
        val regs0 = client.readRegisters()
        val startKey = elf.lineKeyAt(pcOf(regs0))
        var regs = stepOffCurrentBreakpoints() ?: return null
        var pc = pcOf(regs)
        if (isDetachRequested()) return null
        if (lineChanged(startKey, pc)) return buildPause(regs, pc, "单步", 5)
        var steps = 0
        var skipUntilRet = -1L

        while (steps < maxSteps) {
            if (isDetachRequested()) return null

            if (skipUntilRet >= 0) {
                // 没槽位下临时断点：逐指令走进被调函数，直到回到返回地址
                client.stepInstruction()
                val stop = try {
                    rawWaitStop()
                } catch (_: RspCancelledException) {
                    return null
                }
                if (isDetachRequested()) return null
                regs = client.readRegisters()
                pc = pcOf(regs)
                steps++
                if (!isStop(stop)) break
                if (pc == skipUntilRet) {
                    skipUntilRet = -1
                    if (lineChanged(startKey, pc)) break
                }
                continue
            }

            val ret = try {
                elf.callReturnAddress(pc)
            } catch (_: Throwable) {
                null
            }
            if (ret != null) {
                var tempSet = false
                if (hwBreakpoints.size < MAX_BREAKPOINTS) {
                    val reply = try {
                        client.setBreakpoint(ret)
                    } catch (_: Throwable) {
                        ""
                    }
                    if (reply == "OK") {
                        hwBreakpoints.add(ret)
                        tempSet = true
                    }
                }
                if (tempSet) {
                    client.continueExecution()
                    val stop = try {
                        rawWaitStop()
                    } catch (_: RspCancelledException) {
                        try {
                            client.clearBreakpoint(ret)
                        } catch (_: Throwable) {
                        }
                        hwBreakpoints.remove(ret)
                        return null
                    }
                    try {
                        client.clearBreakpoint(ret)
                    } catch (_: Throwable) {
                    }
                    hwBreakpoints.remove(ret)
                    if (isDetachRequested()) return null
                    regs = client.readRegisters()
                    pc = pcOf(regs)
                    steps++
                    if (!isStop(stop)) break
                    if (pc != ret) {
                        // 在返回之前停住 = 命中了用户断点或被 Ctrl+C 打断
                        val reason = if (pc in hwBreakpoints) "断点" else "已暂停"
                        return buildPause(regs, pc, reason, stop.signal)
                    }
                    if (lineChanged(startKey, pc)) break
                    continue
                } else {
                    // 两个槽都被用户断点占了：逐指令跨过这个 call
                    skipUntilRet = ret
                    continue
                }
            }

            client.stepInstruction()
            val stop = try {
                rawWaitStop()
            } catch (_: RspCancelledException) {
                return null
            }
            if (isDetachRequested()) return null
            regs = client.readRegisters()
            pc = pcOf(regs)
            steps++
            if (!isStop(stop)) break
            if (lineChanged(startKey, pc)) break
        }
        return buildPause(regs, pc, "单步", 5)
    }

    /** 跳出当前函数：在 a0 保存的返回地址下临时断点后继续 */
    fun stepOutAndWait(maxSteps: Int = 2000): PauseInfo? {
        val regs0 = client.readRegisters()
        val startKey = elf.lineKeyAt(pcOf(regs0))
        var regs = stepOffCurrentBreakpoints() ?: return null
        var pc = pcOf(regs)
        if (isDetachRequested()) return null
        if (lineChanged(startKey, pc)) return buildPause(regs, pc, "跳出", 5)
        // Xtensa 的 call8 把 a0 高两位换成 callinc（0b10），低 30 位是原地址；
        // ESP32-S3 代码位于 0x40000000..0x4fffffff（IROM 0x420xxxxx / IRAM 0x4037xxxx），
        // 还原时要补回 0x40000000，只 & 0x3fffffff 会得到 0x020xxxxx 这种非法地址。
        val a0 = regs.getOrElse(1) { 0 }.toLong() and 0xffffffffL
        val ret = (a0 and 0x3fffffffL) or 0x40000000L
        // 停在函数入口（entry 还没执行）时 a0 还是更外层窗口的，算出来的地址不指向调用点；
        // 用反汇编校验返回地址前一条确实是 call，否则退化为逐指令单步。
        val retValid = ret != pc && try {
            elf.isAfterCall(ret)
        } catch (_: Throwable) {
            false
        }
        if (!retValid) {
            return stepIntoAndWait(64)
        }
        var steps = 0
        if (hwBreakpoints.size < MAX_BREAKPOINTS) {
            var tempSet = false
            val reply = try {
                client.setBreakpoint(ret)
            } catch (_: Throwable) {
                ""
            }
            if (reply == "OK") {
                hwBreakpoints.add(ret)
                tempSet = true
            }
            if (tempSet) {
                client.continueExecution()
                val stop = try {
                    rawWaitStop()
                } catch (_: RspCancelledException) {
                    try {
                        client.clearBreakpoint(ret)
                    } catch (_: Throwable) {
                    }
                    hwBreakpoints.remove(ret)
                    return null
                }
                try {
                    client.clearBreakpoint(ret)
                } catch (_: Throwable) {
                }
                hwBreakpoints.remove(ret)
                if (isDetachRequested()) return null
                regs = client.readRegisters()
                pc = pcOf(regs)
                val reason = when {
                    pc in hwBreakpoints -> "断点"
                    isStop(stop) -> "跳出"
                    else -> "目标已退出"
                }
                return buildPause(regs, pc, reason, stop.signal)
            }
        }
        // 没槽位：单步到返回地址 / 行变化
        while (steps < maxSteps) {
            if (isDetachRequested()) return null
            client.stepInstruction()
            val stop = try {
                rawWaitStop()
            } catch (_: RspCancelledException) {
                return null
            }
            if (isDetachRequested()) return null
            regs = client.readRegisters()
            pc = pcOf(regs)
            steps++
            if (!isStop(stop)) break
            if (pc == ret || lineChanged(startKey, pc)) break
        }
        return buildPause(regs, pc, "跳出", 5)
    }
}
