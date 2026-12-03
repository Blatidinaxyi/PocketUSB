import io.pocketusb.app.Fat32
import io.pocketusb.app.RootEngine
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
fun main() {
    val a=RootEngine.parse("disk-rw -> \"/storage/emulated/0/Ventoy.img\"\ncdrom -> \"/storage/emulated/0/A B.iso\"")
    check(a.size==2 && a[0].mode=="disk-rw" && a[1].path.endsWith("A B.iso")); check(RootEngine.parse("").isEmpty()); check(runCatching { RootEngine.parse("unexpected") }.isFailure)
    check(RootEngine.quote("a'b")=="'a'\\''b'")
    for (g in listOf(1,8,32,128,200)) {
        val file=File.createTempFile("pocket-test-",".img")
        try {
            if (File.separatorChar == '\\' && file.usableSpace < g * Fat32.GIB) {
                // Keep testing large FAT32 geometries on NTFS without allocating an empty drive.
                val sparse = ProcessBuilder("fsutil", "sparse", "setflag", file.absolutePath)
                    .redirectErrorStream(true).start()
                val output = sparse.inputStream.bufferedReader().use { it.readText() }
                check(sparse.waitFor() == 0) { output }
            }
            Fat32.create(file,g); check(file.length()==g*Fat32.GIB)
            RandomAccessFile(file,"r").use { r ->
                fun sec(lba:Long):ByteBuffer { val a=ByteArray(512); r.seek(lba*512); r.readFully(a); return ByteBuffer.wrap(a).order(ByteOrder.LITTLE_ENDIAN) }
                val m=sec(0); check(m.getShort(510).toInt() and 65535 == 0xAA55); check(m.get(450).toInt()==12)
                val start=m.getInt(454).toLong(); val b=sec(start); val spc=b.get(13).toInt(); val fats=b.getInt(36).toLong(); val total=b.getInt(32).toLong(); val clusters=(total-32-2*fats)/spc
                check(b.getShort(11).toInt()==512 && clusters>=65525 && fats*128>=clusters+2)
                check(sec(start+32).getInt(8)==0x0FFFFFFF); check(sec(start+32+fats).getInt(8)==0x0FFFFFFF); check(sec(start+1).getInt(488).toLong()==clusters-1)
            }
        } finally { file.delete() }
    }
    println("PASS: MSD parsing, shell quoting, FAT32 image structure (1/8/32/128/200 GiB)")
}
