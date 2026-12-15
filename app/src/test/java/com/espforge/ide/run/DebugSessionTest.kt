package com.espforge.ide.run

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 用假 gdbstub（按 ESP-IDF 5.2.5 esp_gdbstub 的真实行为实现：Ctrl+C 进入、
 * g 包寄存器字节序、裸 "OK"、s 后先 OK 再 S05、k 不清断点、只有 2 个硬件断点槽）
 * 跑通整个 [EspDebugger] 会话逻辑。
 */
class DebugSessionTest {

    // ------------------------------------------------------------ 内存管道

    private class PipeIo {
        private val lock = ReentrantLock()
        private val srvCond = lock.newCondition()
        private val cliCond = lock.newCondition()
        private val toServer = ArrayDeque<Int>()
        private val toClient = ArrayDeque<Int>()

        fun clientWrite(data: ByteArray) = lock.withLock {
            for (b in data) toServer.addLast(b.toInt() and 0xff)
            srvCond.signalAll()
        }

        fun serverRead(timeoutMs: Int): Int = lock.withLock {
            val end = System.currentTimeMillis() + timeoutMs
            while (toServer.isEmpty()) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) return -1
                srvCond.await(left, TimeUnit.MILLISECONDS)
            }
            toServer.removeFirst()
        }

        fun serverWrite(data: ByteArray) = lock.withLock {
            for (b in data) toClient.addLast(b.toInt() and 0xff)
            cliCond.signalAll()
        }

        fun clientRead(timeoutMs: Int): ByteArray = lock.withLock {
            val end = System.currentTimeMillis() + timeoutMs
            while (toClient.isEmpty()) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) return ByteArray(0)
                cliCond.await(left, TimeUnit.MILLISECONDS)
            }
            val out = ByteArray(toClient.size)
            var i = 0
            while (toClient.isNotEmpty()) out[i++] = toClient.removeFirst().toByte()
            out
        }

        val client = object : RspIo {
            override fun write(data: ByteArray) = clientWrite(data)
            override fun read(timeoutMs: Int): ByteArray = clientRead(timeoutMs)
        }
    }

    // ------------------------------------------------------------ 假 gdbstub

    private class FakeGdbstub(
        private val pipe: PipeIo,
        val execPath: List<Long>,
        ) {
        val breakpoints = LinkedHashSet<Long>()
        val memory = HashMap<Long, ByteArray>()
        @Volatile var regs = IntArray(35)
        @Volatile var pcIndex = 0
        @Volatile var inDebug = false
        @Volatile var started = false
            private set
        @Volatile var detached = false
            private set
        private val startedLatch = CountDownLatch(1)
        private val thread: Thread = Thread({ run() }, "fake-gdbstub").apply { isDaemon = true; start() }

        init {
            regs[0] = execPath[0].toInt()
            startedLatch.await(2, TimeUnit.SECONDS)
        }

        private fun run() {
            started = true
            startedLatch.countDown()
            var needResumeOk = false
            while (true) {
                val b = pipe.serverRead(200)
                if (b < 0) continue
                if (b == 0x03) {
                    // 运行中/启动中收到 Ctrl+C → 进入调试循环并发停止包
                    if (!inDebug) {
                        inDebug = true
                        detached = false
                        sendPacket("T00000005")
                    }
                    continue
                }
                if (b != '$'.code) continue
                val body = StringBuilder()
                var b2: Int
                while (true) {
                    b2 = pipe.serverRead(1000)
                    if (b2 < 0 || b2 == '#'.code) break
                    body.append(b2.toChar())
                }
                // 校验和两字节（真实 gdbstub 校验通过后先回 '+'）
                pipe.serverRead(1000)
                pipe.serverRead(1000)
                if (b2 != '#'.code) continue
                pipe.serverWrite("+".toByteArray())
                handle(body.toString())
            }
        }

        private fun sendRaw(s: String) = pipe.serverWrite(s.toByteArray(Charsets.US_ASCII))

        private fun sendPacket(body: String) {
            var sum = 0
            for (ch in body) sum = (sum + ch.code) and 0xff
            sendRaw("$$body#%02x".format(sum))
        }

        private fun handle(cmd: String) {
            when {
                cmd == "?" -> sendPacket("T00000005")
                cmd == "g" -> {
                    val sb = StringBuilder()
                    for (w in regs) {
                        for (k in 0 until 4) sb.append("%02x".format((w ushr (8 * k)) and 0xff))
                    }
                    sendPacket(sb.toString())
                }
                cmd.startsWith("m") -> {
                    val parts = cmd.substring(1).split(",")
                    val addr = parts[0].toLong(16)
                    val len = parts[1].toInt(16)
                    val chunk = memory[addr]
                    if (chunk == null || chunk.size < len) {
                        sendPacket("E01")
                    } else {
                        sendPacket(chunk.take(len).joinToString("") { "%02x".format(it.toInt() and 0xff) })
                    }
                }
                cmd.startsWith("Z0,") -> {
                    val addr = cmd.split(",")[1].toLong(16)
                    if (breakpoints.size >= 2 && addr !in breakpoints) {
                        sendPacket("E02")
                    } else {
                        breakpoints.add(addr)
                        sendPacket("OK")
                    }
                }
                cmd.startsWith("z0,") -> {
                    val addr = cmd.split(",")[1].toLong(16)
                    breakpoints.remove(addr)
                    sendPacket("OK")
                }
                cmd == "c" -> {
                    sendRaw("OK")
                    // 从当前 PC（含）沿执行路径找第一个断点：和真实硬件行为一致，停在断点地址上再 c 会立刻重触发
                    var hit = -1
                    for (i in pcIndex until execPath.size) {
                        if (execPath[i] in breakpoints) {
                            hit = i
                            break
                        }
                    }
                    if (hit >= 0) {
                        pcIndex = hit
                        regs[0] = execPath[hit].toInt()
                        sendPacket("T00000005")
                    } else {
                        inDebug = false
                    }
                }
                cmd == "s" -> {
                    sendRaw("OK")
                    if (pcIndex + 1 < execPath.size) pcIndex++
                    regs[0] = execPath[pcIndex].toInt()
                    sendPacket("S05")
                    // 真机（ESP-IDF 5.2.5 gdbstub_handle_debug_int）单步后除了 S05 还会
                    // 补发一份 T05 停止包，客户端必须把它当杂包丢掉，不能当成下一条命令的回复
                    sendPacket("T05")
                }
                cmd == "k" -> {
                    sendRaw("OK")
                    detached = true
                    inDebug = false
                    // 真实 gdbstub 的 k 不会清 bp_list —— 这里也不清，测试客户端是否先 z0
                }
                else -> sendPacket("")
            }
        }
    }

    // ------------------------------------------------------------ 假 ELF

    private class FakeDebugElf(
        private val lines: Map<Long, Pair<String, Int>>,
        private val addrs: Map<Pair<String, Int>, Long>,
        private val calls: Map<Long, Long> = emptyMap(),
        private val afterCall: Set<Long> = emptySet(),
    ) : DebugElf {
        override fun prepare(onProgress: (String) -> Unit) {}
        override fun addressOfLine(relPath: String, line: Int): Long? = addrs[relPath to line]
        override fun lineKeyAt(pc: Long): Pair<String, Int>? = lines[pc]
        override fun symbolize(pc: Long): ElfDebugInfo.SourcePos? {
            val (file, line) = lines[pc] ?: return null
            return ElfDebugInfo.SourcePos("app_main", file, line, file, File(file))
        }

        override fun variablesAt(
            pc: Long,
            regs: IntArray,
            readMem: (Long, Int) -> ByteArray?,
        ): List<Pair<String, String>> = listOf("pc" to "0x%08x".format(pc))

        override fun callReturnAddress(pc: Long): Long? = calls[pc]
        override fun isAfterCall(addr: Long): Boolean = addr in afterCall
    }

    private fun buildSession(
        execPath: List<Long>,
        lines: Map<Long, Pair<String, Int>>,
        addrs: Map<Pair<String, Int>, Long>,
        calls: Map<Long, Long> = emptyMap(),
        afterCall: Set<Long> = emptySet(),
    ): Triple<EspDebugger, FakeGdbstub, AtomicBoolean> {
        val pipe = PipeIo()
        val stub = FakeGdbstub(pipe, execPath)
        val elf = FakeDebugElf(lines, addrs, calls, afterCall)
        val detachReq = AtomicBoolean(false)
        val dbg = EspDebugger(pipe.client, elf, isDetachRequested = { detachReq.get() })
        return Triple(dbg, stub, detachReq)
    }

    @Test
    fun attachPauseSyncBreakpointsAndContinueToBreakpoint() {
        val (dbg, stub, _) = buildSession(
            execPath = listOf(0x100, 0x103, 0x105, 0x107),
            lines = mapOf(
                0x100L to ("main/main.c" to 10),
                0x103L to ("main/main.c" to 10),
                0x105L to ("main/main.c" to 11),
                0x107L to ("main/main.c" to 12),
            ),
            addrs = mapOf(
                ("main/main.c" to 10) to 0x100L,
                ("main/main.c" to 11) to 0x105L,
                ("main/main.c" to 12) to 0x107L,
                // 第 13 行有地址但不在执行路径上（用来占满槽位）
                ("main/main.c" to 13) to 0x300L,
            ),
        )
        assertTrue(dbg.attach(attempts = 1, perAttemptMs = 800))
        val p0 = dbg.pauseNow()
        assertEquals(0x100L, p0.pc)
        assertEquals(10, p0.line)
        assertEquals("app_main", p0.func)
        assertEquals("0x00000100", p0.vars[0].second)

        // 3 个有效断点 + 1 个空行：只有前 2 个进硬件槽
        val sync = dbg.syncBreakpoints(
            listOf(
                BreakpointSpec("main/main.c", 10),
                BreakpointSpec("main/main.c", 11),
                BreakpointSpec("main/main.c", 12),
                BreakpointSpec("main/main.c", 99),
            )
        )
        assertEquals(listOf(0x100L, 0x105L), sync.activeAddrs)
        assertEquals(listOf(12), sync.overflow.map { it.line })
        assertEquals(listOf(99), sync.unresolved.map { it.line })
        assertEquals(setOf(0x100L, 0x105L), stub.breakpoints)

        // 继续：当前 PC 正好停在断点 0x100 上，客户端必须先脱开断点单步过它再 c
        val p1 = dbg.continueAndWait()!!
        assertEquals(0x105L, p1.pc)
        assertEquals("断点", p1.reason)
        assertEquals(11, p1.line)
        assertEquals(setOf(0x100L, 0x105L), stub.breakpoints)

        // 单步进入：0x105 → 0x107，第 11 行 → 第 12 行
        val p2 = dbg.stepIntoAndWait()!!
        assertEquals(0x107L, p2.pc)
        assertEquals(12, p2.line)
        assertTrue(0x105L in stub.breakpoints)

        // 内存读（gdbstub m 包）
        stub.memory[0x3ffc0000L] = byteArrayOf(1, 2, 3, 4)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), dbg.client.readMemory(0x3ffc0000L, 4))

        // 脱离：必须先 z0 清掉所有断点（假 gdbstub 和真的一样，k 不清断点）
        dbg.detach()
        Thread.sleep(120)
        assertTrue(stub.breakpoints.isEmpty())
        assertTrue(stub.detached)
        assertFalse(dbg.attached)
    }

    @Test
    fun stepOverSkipsCallWithTemporaryBreakpoint() {
        // 0x100 是 call（返回地址 0x103），真正执行会进入 0x200/0x202（第 50 行）
        val (dbg, stub, _) = buildSession(
            execPath = listOf(0x100, 0x200, 0x202, 0x103, 0x105),
            lines = mapOf(
                0x100L to ("main.c" to 10),
                0x200L to ("main.c" to 50),
                0x202L to ("main.c" to 50),
                0x103L to ("main.c" to 10),
                0x105L to ("main.c" to 11),
            ),
            addrs = mapOf(("main.c" to 10) to 0x100L, ("main.c" to 11) to 0x105L),
            calls = mapOf(0x100L to 0x103L),
        )
        assertTrue(dbg.attach(1, 800))
        val p = dbg.stepOverAndWait()!!
        assertEquals(0x105L, p.pc)
        assertEquals(11, p.line)
        assertEquals("单步", p.reason)
        // 临时断点已摘掉
        assertTrue(stub.breakpoints.isEmpty())
    }

    @Test
    fun stepOverFallsBackToInstructionSteppingWhenSlotsFull() {
        // 用户已占满 2 个硬件断点（放在执行路径之外），stepOver 仍要跨过 call 且不进入第 50 行
        val (dbg, stub, _) = buildSession(
            execPath = listOf(0x100, 0x200, 0x202, 0x103, 0x105),
            lines = mapOf(
                0x100L to ("main.c" to 10),
                0x200L to ("main.c" to 50),
                0x202L to ("main.c" to 50),
                0x103L to ("main.c" to 10),
                0x105L to ("main.c" to 11),
            ),
            addrs = mapOf(
                ("main.c" to 10) to 0x100L,
                ("main.c" to 11) to 0x105L,
                ("main.c" to 12) to 0x300L,
                ("main.c" to 13) to 0x302L,
            ),
            calls = mapOf(0x100L to 0x103L),
        )
        assertTrue(dbg.attach(1, 800))
        val sync = dbg.syncBreakpoints(
            listOf(BreakpointSpec("main.c", 12), BreakpointSpec("main.c", 13))
        )
        assertEquals(2, sync.activeAddrs.size)
        assertEquals(setOf(0x300L, 0x302L), stub.breakpoints)

        val p = dbg.stepOverAndWait()!!
        assertEquals(0x105L, p.pc)
        assertEquals(11, p.line)
        // 用户断点原封不动
        assertEquals(setOf(0x300L, 0x302L), stub.breakpoints)
    }

    @Test
    fun stepIntoStopsInCallee() {
        val (dbg, _, _) = buildSession(
            execPath = listOf(0x100, 0x200, 0x202, 0x103, 0x105),
            lines = mapOf(
                0x100L to ("main.c" to 10),
                0x200L to ("main.c" to 50),
                0x202L to ("main.c" to 50),
                0x103L to ("main.c" to 10),
                0x105L to ("main.c" to 11),
            ),
            addrs = mapOf(("main.c" to 10) to 0x100L),
            calls = mapOf(0x100L to 0x103L),
        )
        assertTrue(dbg.attach(1, 800))
        val p = dbg.stepIntoAndWait()!!
        assertEquals(0x200L, p.pc)
        assertEquals(50, p.line)
    }

    @Test
    fun stopWhileRunningInterruptsAndReturnsNull() {
        val (dbg, stub, detachReq) = buildSession(
            execPath = listOf(0x100, 0x103),
            lines = mapOf(0x100L to ("main.c" to 10), 0x103L to ("main.c" to 10)),
            addrs = mapOf(("main.c" to 10) to 0x100L),
        )
        assertTrue(dbg.attach(1, 800))
        var result: PauseInfo? = PauseInfo(0, IntArray(0), "placeholder", null, null, null, 0, emptyList(), 0)
        val t = Thread {
            result = dbg.continueAndWait()
        }
        t.start()
        // 等假 gdbstub 真的恢复运行（收到 c 后 inDebug=false）
        val deadline = System.currentTimeMillis() + 1500
        while (stub.inDebug && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertFalse(stub.inDebug)
        detachReq.set(true)
        dbg.interrupt()
        t.join(2500)
        assertFalse(t.isAlive)
        assertNull(result)
        // 打断后控制器会调 detach()
        dbg.detach()
        Thread.sleep(120)
        assertTrue(stub.detached)
    }

    @Test
    fun syncWithEmptyListClearsAllHardwareBreakpoints() {
        val (dbg, stub, _) = buildSession(
            execPath = listOf(0x100),
            lines = mapOf(0x100L to ("main.c" to 10)),
            addrs = mapOf(("main.c" to 10) to 0x100L),
        )
        assertTrue(dbg.attach(1, 800))
        assertEquals(1, dbg.syncBreakpoints(listOf(BreakpointSpec("main.c", 10))).activeAddrs.size)
        assertEquals(setOf(0x100L), stub.breakpoints)
        val cleared = dbg.syncBreakpoints(emptyList())
        assertEquals(0, cleared.activeAddrs.size)
        assertTrue(stub.breakpoints.isEmpty())
    }

    @Test
    fun stepOutRestoresCall8ReturnAddressFromA0() {
        // 真机返回值：a0 高两位是 callinc(0b10)，低 30 位是返回地址去掉 0x40000000 后的值。
        // 0x82000103 应还原成 0x42000103（之前只掩码得到 0x02000103，临时断点下错地址）。
        val (dbg, stub, _) = buildSession(
            execPath = listOf(0x42000200, 0x42000103, 0x42000105),
            lines = mapOf(
                0x42000200L to ("main.c" to 50),
                0x42000103L to ("main.c" to 10),
                0x42000105L to ("main.c" to 11),
            ),
            addrs = mapOf(
                ("main.c" to 10) to 0x42000200L,
                ("main.c" to 11) to 0x42000105L,
            ),
            afterCall = setOf(0x42000103L),
        )
        assertTrue(dbg.attach(1, 800))
        stub.regs[1] = 0x82000103.toInt()
        val p = dbg.stepOutAndWait()!!
        assertEquals(0x42000103L, p.pc)
        assertEquals("跳出", p.reason)
        // 临时断点已摘掉
        assertTrue(stub.breakpoints.isEmpty())
    }

    @Test
    fun gdbClientReadsMemoryAndRegistersFromStubFormat() {
        val (dbg, stub, _) = buildSession(
            execPath = listOf(0x42000004),
            lines = mapOf(0x42000004L to ("main.c" to 6)),
            addrs = mapOf(("main.c" to 6) to 0x42000004L),
        )
        assertTrue(dbg.attach(1, 800))
        stub.regs[0] = 0x42000004
        stub.regs[2] = 0x3fcebd40.toInt()
        val regs = dbg.client.readRegisters()
        assertEquals(0x42000004, regs[0])
        assertEquals(0x3fcebd40.toInt(), regs[2])
        // 错误包（读不存在的内存）返回 null
        assertNull(dbg.client.readMemory(0x12340000L, 4))
    }
}
