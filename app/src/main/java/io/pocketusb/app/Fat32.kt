package io.pocketusb.app

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Creates a partitioned FAT32 image, never opens a physical block device. */
object Fat32 {
    const val GIB = 1024L * 1024 * 1024
    private const val START = 2048L
    private const val RESERVED = 32
    private fun sector() = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
    private fun ByteBuffer.u16(offset: Int, n: Int) { putShort(offset, n.toShort()) }
    private fun ByteBuffer.u32(offset: Int, n: Long) { putInt(offset, n.toInt()) }
    private fun ByteBuffer.ascii(offset: Int, text: String) { text.toByteArray(Charsets.US_ASCII).forEachIndexed { i,b -> put(offset+i,b) } }
    private fun ByteBuffer.signature() { put(510, 0x55); put(511, 0xAA.toByte()) }
    fun create(file: File, gib: Int) {
        require(gib in 1..128) { "Допустимый размер: 1–128 ГиБ" }
        require(file.isFile && file.length() == 0L) { "Нужен новый пустой обычный файл" }
        val sectors = gib * GIB / 512
        val total = sectors - START
        val spc = when { gib <= 8 -> 8; gib <= 16 -> 16; gib <= 32 -> 32; else -> 64 }
        val fat = ((total - RESERVED) / spc + 2 + 127) / 128
        val clusters = (total - RESERVED - 2*fat) / spc
        require(clusters >= 65525 && clusters < 0x0FFFFFF5 && fat*128 >= clusters+2)
        RandomAccessFile(file, "rw").use { out ->
            fun write(lba: Long, b: ByteBuffer) { out.seek(lba*512); out.write(b.array()) }
            out.setLength(gib*GIB)
            val mbr = sector().apply {
                put(446+1, 0x20); put(446+2, 0x21); put(446+3, 0)
                put(446+4, 0x0C); put(446+5, 0xFE.toByte()); put(446+6, 0xFF.toByte()); put(446+7, 0xFF.toByte())
                u32(454, START); u32(458, total); signature()
            }
            write(0,mbr)
            val boot = sector().apply {
                put(0,0xEB.toByte()); put(1,0x58); put(2,0x90.toByte()); ascii(3,"MSWIN4.1")
                u16(11,512); put(13,spc.toByte()); u16(14,RESERVED); put(16,2)
                put(21,0xF8.toByte()); u16(24,63); u16(26,255); u32(28,START); u32(32,total)
                u32(36,fat); u32(44,2); u16(48,1); u16(50,6)
                put(64,0x80.toByte()); put(66,0x29); u32(67,System.currentTimeMillis() and 0xFFFFFFFFL)
                ascii(71,"NO NAME    "); ascii(82,"FAT32   "); signature()
            }
            val info = sector().apply { u32(0,0x41615252); u32(484,0x61417272); u32(488,clusters-1); u32(492,3); u32(508,0xAA550000L) }
            write(START,boot); write(START+1,info); write(START+6,boot); write(START+7,info)
            val head = sector().apply { u32(0,0x0FFFFFF8); u32(4,0x0FFFFFFF); u32(8,0x0FFFFFFF) }
            write(START+RESERVED,head); write(START+RESERVED+fat,head)
            // Newly extended file is zero-filled, including unused FAT entries and root cluster.
            out.fd.sync()
        }
    }
}
