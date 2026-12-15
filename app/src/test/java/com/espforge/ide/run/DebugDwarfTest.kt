package com.espforge.ide.run

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 夹具文本全部来自真机（arm64 平板）上运行资源包里的 xtensa-esp32s3-elf-readelf 2.39
 * 对同一份 `main.c` 的真实输出（-O0 / -Og / -O2 三种优化级别）。
 */
class DebugDwarfTest {

    private val decodedLineOg = """
        Contents of the .debug_line section:

        main.c:
        File name                            Line number    Starting address    View    Stmt
        main.c                                         6          0x42000004               x
        main.c                                         6          0x42000004       1
        main.c                                         7          0x42000007       2       x
        main.c                                         7          0x42000007       3
        main.c                                         8          0x42000009       4       x
        main.c                                         8          0x42000009       5
        main.c                                         9          0x4200000d       6       x
        main.c                                         9          0x4200000d       7
        main.c                                        10          0x42000010       8
        main.c                                        12          0x42000014       9       x
        main.c                                        13          0x42000017      10       x
        main.c                                        14          0x42000017      11       x
        main.c                                        14          0x42000017      12
        main.c                                        15          0x4200001e      13       x
        main.c                                        16          0x4200001e      14       x
        main.c                                        16          0x4200001e      15
        main.c                                        17          0x42000023      16       x
        main.c                                        17          0x42000023      17
        main.c                                        15          0x42000027      18       x
        main.c                                         -          0x4200002a
    """.trimIndent()

    private val framesOg = """
        Contents of the .debug_frame section:


        00000000 0000000c ffffffff CIE
          Version:               3
          Augmentation:          ""
          Code alignment factor: 1
          Data alignment factor: -4
          Return address column: 0

          DW_CFA_def_cfa: r1 ofs 0

        00000010 00000014 00000000 FDE cie=00000000 pc=42000004..42000014
          DW_CFA_advance_loc4: 3 to 42000007
          DW_CFA_def_cfa_offset: 48
          DW_CFA_nop

        00000028 00000014 00000000 FDE cie=00000000 pc=42000014..4200002a
          DW_CFA_advance_loc4: 3 to 42000017
          DW_CFA_def_cfa_offset: 32
          DW_CFA_nop
    """.trimIndent()

    private val locOg = """
        Contents of the .debug_loclists section:

            Offset   Begin            End              Expression

            0000000c v0000001 v0000000 location view pair

            0000000e v0000001 v0000000 views at 0000000c for:
                     42000017 4200001e (DW_OP_lit0; DW_OP_stack_value)
            00000014 <End of list>

            00000015 v0000000 v0000000 location view pair
            00000017 v0000000 v0000000 location view pair

            00000019 v0000000 v0000000 views at 00000015 for:
                     42000004 42000010 (DW_OP_reg2 (r2))
            0000001e v0000000 v0000000 views at 00000017 for:
                     42000010 42000014 (DW_OP_fbreg: -48)
            00000024 <End of list>

            00000025 v0000000 v0000000 location view pair

            00000027 v0000000 v0000000 views at 00000025 for:
                     42000009 42000014 (DW_OP_reg8 (r8))
            0000002c <End of list>
    """.trimIndent()

    private val locO2 = """
        Contents of the .debug_loclists section:

            Offset   Begin            End              Expression

            0000000c v0000000 v0000000 location view pair
            0000000e v0000000 v0000000 location view pair

            00000010 v0000000 v0000000 views at 0000000c for:
                     42000000 42000008 (DW_OP_reg2 (r2))
            00000015 v0000000 v0000000 views at 0000000e for:
                     42000008 4200000c (DW_OP_entry_value: (DW_OP_reg2 (r2)); DW_OP_stack_value)
            0000001d <End of list>

            0000001e v0000001 v0000000 location view pair
            00000020 v0000000 v0000000 location view pair
            00000022 v0000000 v0000000 location view pair

            00000024 v0000001 v0000000 views at 0000001e for:
                     42000003 42000008 (DW_OP_breg2 (r2): 0; DW_OP_breg3 (r3): 0; DW_OP_plus; DW_OP_stack_value)
            0000002e v0000000 v0000000 views at 00000020 for:
                     42000008 4200000a (DW_OP_reg2 (r2))
            00000033 v0000000 v0000000 views at 00000022 for:
                     4200000a 4200000c (DW_OP_entry_value: (DW_OP_reg2 (r2)); DW_OP_breg3 (r3): 0; DW_OP_plus; DW_OP_stack_value)
            0000003e <End of list>
    """.trimIndent()

    private val infoOg = """
        Contents of the .debug_info section:

          Compilation Unit @ offset 0x0:
           Length:        0x11e (32-bit)
           Version:       5
           Unit Type:     DW_UT_compile (1)
           Abbrev Offset: 0x0
           Pointer Size:  4
         <0><c>: Abbrev Number: 4 (DW_TAG_compile_unit)
            <d>   DW_AT_producer    : (indirect string, offset: 0x3b): GNU C17 12.2.0 -g -Og
            <11>   DW_AT_name        : (indirect line string, offset: 0x30): main.c
            <16>   DW_AT_comp_dir    : (indirect line string, offset: 0x0): /data/user/0/com.espforge.ide.dev/files/dbgtest
         <1><5e>: Abbrev Number: 5 (DW_TAG_base_type)
            <5f>   DW_AT_byte_size   : 4
            <60>   DW_AT_encoding    : 5	(signed)
            <61>   DW_AT_name        : (indirect string, offset: 0x7e): int
         <1><65>: Abbrev Number: 1 (DW_TAG_base_type)
            <66>   DW_AT_byte_size   : 4
            <67>   DW_AT_encoding    : 7	(unsigned)
            <68>   DW_AT_name        : unsigned int
         <1><6c>: Abbrev Number: 6 (DW_TAG_structure_type)
            <6d>   DW_AT_byte_size   : 8
            <6e>   DW_AT_decl_file   : 1
            <6f>   DW_AT_decl_line   : 3
            <70>   DW_AT_decl_column : 9
            <71>   DW_AT_sibling     : <0x88>
         <2><75>: Abbrev Number: 2 (DW_TAG_member)
            <76>   DW_AT_name        : x
            <78>   DW_AT_decl_file   : 1
            <78>   DW_AT_decl_line   : 3
            <79>   DW_AT_type        : <0x5e>
            <7d>   DW_AT_data_member_location: 0
         <2><7e>: Abbrev Number: 2 (DW_TAG_member)
            <7f>   DW_AT_name        : y
            <81>   DW_AT_decl_file   : 1
            <82>   DW_AT_type        : <0x5e>
            <86>   DW_AT_data_member_location: 4
         <2><87>: Abbrev Number: 0
         <1><88>: Abbrev Number: 7 (DW_TAG_typedef)
            <89>   DW_AT_name        : (indirect string, offset: 0x0): point_t
            <8d>   DW_AT_decl_file   : 1
            <90>   DW_AT_type        : <0x6c>
         <1><94>: Abbrev Number: 8 (DW_TAG_variable)
            <95>   DW_AT_name        : (indirect string, offset: 0x8c): g_counter
            <9c>   DW_AT_type        : <0x5e>
            <a0>   DW_AT_location    : 5 byte block: 3 0 0 0 0 	(DW_OP_addr: 0)
         <1><a6>: Abbrev Number: 9 (DW_TAG_subprogram)
            <a7>   DW_AT_external    : 1
            <a7>   DW_AT_name        : (indirect string, offset: 0x75): app_main
            <ab>   DW_AT_decl_file   : 1
            <ac>   DW_AT_decl_line   : 12
            <ad>   DW_AT_decl_column : 6
            <ae>   DW_AT_prototyped  : 1
            <ae>   DW_AT_low_pc      : 0x42000014
            <b2>   DW_AT_high_pc     : 0x16
            <b6>   DW_AT_frame_base  : 1 byte block: 9c 	(DW_OP_call_frame_cfa)
            <b8>   DW_AT_call_all_calls: 1
            <b8>   DW_AT_sibling     : <0xcd>
         <2><bc>: Abbrev Number: 3 (DW_TAG_variable)
            <bd>   DW_AT_name        : i
            <bf>   DW_AT_decl_file   : 1
            <bf>   DW_AT_decl_line   : 13
            <c0>   DW_AT_decl_column : 9
            <c0>   DW_AT_type        : <0x5e>
            <c4>   DW_AT_location    : 0xe (location list)
            <c8>   DW_AT_GNU_locviews: 0xc
         <2><cc>: Abbrev Number: 0
         <1><cd>: Abbrev Number: 10 (DW_TAG_subprogram)
            <ce>   DW_AT_external    : 1
            <ce>   DW_AT_name        : add
            <d2>   DW_AT_decl_file   : 1
            <d3>   DW_AT_decl_line   : 6
            <d4>   DW_AT_decl_column : 31
            <d5>   DW_AT_prototyped  : 1
            <d5>   DW_AT_type        : <0x5e>
            <d9>   DW_AT_low_pc      : 0x42000004
            <dd>   DW_AT_high_pc     : 0x10
            <e1>   DW_AT_frame_base  : 1 byte block: 9c 	(DW_OP_call_frame_cfa)
            <e3>   DW_AT_call_all_calls: 1
         <2><e3>: Abbrev Number: 11 (DW_TAG_formal_parameter)
            <e4>   DW_AT_name        : a
            <e6>   DW_AT_decl_file   : 1
            <e7>   DW_AT_decl_line   : 6
            <e8>   DW_AT_decl_column : 39
            <e9>   DW_AT_type        : <0x5e>
            <ed>   DW_AT_location    : 0x19 (location list)
            <f1>   DW_AT_GNU_locviews: 0x15
         <2><f5>: Abbrev Number: 12 (DW_TAG_formal_parameter)
            <f6>   DW_AT_name        : b
            <f8>   DW_AT_decl_file   : 1
            <f9>   DW_AT_decl_line   : 6
            <fa>   DW_AT_decl_column : 46
            <fb>   DW_AT_type        : <0x5e>
            <ff>   DW_AT_location    : 1 byte block: 53 	(DW_OP_reg3 (r3))
         <2><101>: Abbrev Number: 3 (DW_TAG_variable)
            <102>   DW_AT_name        : sum
            <106>   DW_AT_decl_file   : 1
            <106>   DW_AT_decl_line   : 7
            <107>   DW_AT_decl_column : 9
            <107>   DW_AT_type        : <0x5e>
            <10b>   DW_AT_location    : 0x27 (location list)
            <10f>   DW_AT_GNU_locviews: 0x25
         <2><113>: Abbrev Number: 13 (DW_TAG_variable)
            <114>   DW_AT_name        : p
            <116>   DW_AT_decl_file   : 1
            <117>   DW_AT_decl_line   : 8
            <118>   DW_AT_decl_column : 13
            <119>   DW_AT_type        : <0x88>
            <11d>   DW_AT_location    : 2 byte block: 91 50 	(DW_OP_fbreg: -48)
         <2><120>: Abbrev Number: 0
         <1><121>: Abbrev Number: 0
    """.trimIndent()

    @Test
    fun lineTableResolvesLinesAddressesAndRanges() {
        val t = LineTable.parse(decodedLineOg)
        assertEquals(0x42000004L, t.addressOf("main.c", 6))
        assertEquals(0x42000017L, t.addressOf("main.c", 13))
        assertEquals(0x4200001eL, t.addressOf("main.c", 16))
        assertEquals(0x42000023L, t.addressOf("main.c", 17))
        assertNull(t.addressOf("main.c", 99))
        // 相对路径也能匹配
        assertEquals(0x42000023L, t.addressOf("main/main.c", 17))
        val row = t.lineAt(0x4200000a)
        assertNotNull(row)
        assertEquals(8, row!!.line)
        // 0x4200001e 同时是第 15、16 行的起点：后一个 view 生效
        assertEquals(16, t.lineAt(0x4200001f)!!.line)
    }

    @Test
    fun frameTableComputesCfaWithRegisterAndOffset() {
        val frames = FrameTable.parse(framesOg)
        fun regs(a1: Long): IntArray {
            val r = IntArray(35)
            r[2] = a1.toInt()
            return r
        }
        // add: entry a1,48；0x42000007 起 CFA = a1 + 48；之前是 CIE 的 r1 + 0
        assertEquals(0x3ffc0030L, frames.cfaAt(0x42000004, regs(0x3ffc0030)))
        assertEquals(0x3ffc0030L, frames.cfaAt(0x42000008, regs(0x3ffc0000)))
        // app_main: 0x42000017 起 CFA = a1 + 32
        assertEquals(0x3ffc0020L, frames.cfaAt(0x42000020, regs(0x3ffc0000)))
        assertNull(frames.cfaAt(0x50000000, regs(0x3ffc0000)))
    }

    @Test
    fun locListsParsesInlineAndListExpressions() {
        val lists = LocationLists.parse(locOg)
        assertEquals(
            listOf(DwarfOp.Lit(0), DwarfOp.StackValue),
            lists.exprAt(0xe, 0x42000018),
        )
        assertNull(lists.exprAt(0xe, 0x42000020))
        assertEquals(listOf(DwarfOp.Reg(2)), lists.exprAt(0x19, 0x42000006))
        assertEquals(listOf(DwarfOp.Fbreg(-48)), lists.exprAt(0x19, 0x42000012))
        assertEquals(listOf(DwarfOp.Reg(8)), lists.exprAt(0x27, 0x4200000a))
    }

    @Test
    fun locListsParsesO2StackMachineExpressions() {
        val lists = LocationLists.parse(locO2)
        val sum = lists.exprAt(0x24, 0x42000004)!!
        assertEquals(
            listOf(DwarfOp.Breg(2, 0), DwarfOp.Breg(3, 0), DwarfOp.Plus, DwarfOp.StackValue),
            sum,
        )
        val a = lists.exprAt(0x10, 0x42000007)!!
        assertEquals(listOf(DwarfOp.Reg(2)), a)
        // entry_value 解析成 Unknown，取值时会显示 <无法计算> 而不是崩
        val after = lists.exprAt(0x10, 0x42000008)!!
        assertTrue(after.any { it is DwarfOp.Unknown })
    }

    @Test
    fun dwarfInfoParsesFunctionsVariablesAndTypes() {
        val info = DwarfInfoParser.parse(infoOg)
        assertEquals(2, info.funcs.size)
        val add = info.funcAt(0x42000005)!!
        assertEquals("add", add.name)
        assertEquals(0x42000004L, add.low)
        assertEquals(0x42000014L, add.high)
        assertEquals(listOf(DwarfOp.Cfa), add.frameBase)
        assertEquals(listOf("a", "b", "sum", "p"), add.vars.map { it.name })
        assertEquals(0x5eL, add.vars[0].typeOffset)
        assertEquals(0x19L, add.vars[0].location!!.listOffset)
        assertEquals(listOf(DwarfOp.Reg(3)), add.vars[1].location!!.expr)
        assertEquals(listOf(DwarfOp.Fbreg(-48)), add.vars[3].location!!.expr)

        val app = info.funcAt(0x42000020)!!
        assertEquals("app_main", app.name)
        assertEquals(listOf("i"), app.vars.map { it.name })

        val pt = info.typeAt(0x88)!!
        assertEquals("DW_TAG_typedef", pt.tag)
        assertEquals("point_t", pt.name)
        assertEquals(0x6cL, pt.ref)
        val st = info.typeAt(0x6c)!!
        assertEquals(listOf("x", "y"), st.members.map { it.name })
        assertEquals(listOf(0, 4), st.members.map { it.offset })
        assertEquals("int", info.typeAt(0x5e)!!.name)
        assertEquals("signed", info.typeAt(0x5e)!!.encoding)
    }

    @Test
    fun valuesAtOgPausePointAreResolvedFromRegistersAndStack() {
        val info = DwarfInfoParser.parse(infoOg)
        val lists = LocationLists.parse(locOg)
        val frames = FrameTable.parse(framesOg)
        val values = DwarfValues(info, lists, frames)
        val add = info.funcAt(0x4200000a)!!

        val regs = IntArray(35)
        val pc = 0x4200000aL
        regs[0] = pc.toInt()
        regs[2] = 0x3ffc0000.toInt() // a1 = sp
        regs[3] = 5 // a2 = a
        regs[4] = 7 // a3 = b
        regs[9] = 12 // a8 = sum

        // 栈：CFA = a1 + 48 = 0x3ffc0030；p 在 fbreg -48 = 0x3ffc0000：{x=5, y=7}
        val stack = intBytes(5) + intBytes(7)
        val base = 0x3ffc0000L
        val readMem: (Long, Int) -> ByteArray? = { addr, len ->
            val off = (addr - base).toInt()
            if (off < 0 || off + len > stack.size) null else stack.copyOfRange(off, off + len)
        }

        val vars = values.variables(add, pc, regs, readMem).toMap()
        assertEquals("5", vars["a"])
        assertEquals("7", vars["b"])
        assertEquals("12", vars["sum"])
        assertEquals("{ x = 5, y = 7 }", vars["p"])

        // app_main 的 i：-Og 优化成立即数 0（DW_OP_lit0; DW_OP_stack_value）
        val app = info.funcAt(0x42000018)!!
        val regs2 = IntArray(35)
        regs2[0] = 0x42000018
        regs2[2] = 0x3ffc0000.toInt()
        val vars2 = values.variables(app, 0x42000018, regs2, readMem).toMap()
        assertEquals("0", vars2["i"])
    }

    @Test
    fun addrLocationParsesDiscriminatorSuffix() {
        val loc = AddrLocation.parse(
            "app_main\n/data/user/0/com.espforge.ide.dev/files/dbgtest/main.c:16 (discriminator 1)\n"
        )!!
        assertEquals("app_main", loc.func)
        assertEquals("/data/user/0/com.espforge.ide.dev/files/dbgtest/main.c", loc.file)
        assertEquals(16, loc.line)
        assertEquals("", AddrLocation.parse("??\n??:0")!!.func ?: "")
        assertNull(AddrLocation.parse("??\n??:0")!!.file)
    }

    private fun intBytes(v: Int): ByteArray = byteArrayOf(
        (v and 0xff).toByte(),
        ((v shr 8) and 0xff).toByte(),
        ((v shr 16) and 0xff).toByte(),
        ((v shr 24) and 0xff).toByte(),
    )
}
