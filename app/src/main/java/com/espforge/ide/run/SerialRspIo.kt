package com.espforge.ide.run

import com.espforge.ide.serial.SerialConnection
import java.io.IOException

/** 把 USB 串口包装成 GDB RSP 的字节通道（调试期间串口读线程必须停掉） */
class SerialRspIo(private val conn: SerialConnection) : RspIo {
    override fun write(data: ByteArray) {
        if (conn.write(data, 2000) < 0) throw IOException("串口写入失败")
    }

    override fun read(timeoutMs: Int): ByteArray {
        return conn.read(timeoutMs.coerceIn(1, 500))
    }
}
