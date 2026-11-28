package io.pocketusb.app

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

object RootEngine {
    data class Result(val code: Int, val output: String)
    data class Device(val mode: String, val path: String)
    fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"
    fun run(command: String, timeout: Long = 35): Result {
        val p = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        val output = StringBuilder()
        val reader = thread(isDaemon=true) { runCatching { p.inputStream.bufferedReader().useLines { lines -> lines.forEach { if(output.length < 65536) output.append(it).append('\n') } } } }
        if (!p.waitFor(timeout, TimeUnit.SECONDS)) { p.destroyForcibly(); reader.join(1000); error("ROOT-команда не завершилась. Проверь Magisk и обнови статус.") }
        reader.join(2000)
        return Result(p.exitValue(), output.toString().trim())
    }
    private fun checked(cmd: String): String {
        val r = run(cmd)
        check(r.code == 0) { "Ошибка MSD (${r.code}): ${r.output}" }
        return r.output
    }
    private fun cli(abi: String): String {
        require(abi in listOf("arm64-v8a","armeabi-v7a","x86_64")) { "Архитектура не поддерживается: $abi" }
        return quote("/data/adb/modules/com.chiller3.msd/msd-tool.$abi") + " client "
    }
    fun checkRoot() = checked("id -u") == "0"
    fun functions(abi: String) = checked(cli(abi)+"get-functions")
    // Rust Debug string from MSD. Reject unknown escape sequences instead of silently changing a path.
    private fun unescape(s: String): String {
        val out=StringBuilder(); var i=0
        while(i<s.length) {
            val c=s[i++]; if(c!='\\') { out.append(c); continue }
            require(i<s.length); when(val e=s[i++]) {
                '\\','"','\'' -> out.append(e)
                'n' -> out.append('\n'); 'r' -> out.append('\r'); 't' -> out.append('\t'); '0' -> out.append('\u0000')
                else -> error("Неизвестный формат пути MSD: $e")
            }
        }
        return out.toString()
    }
    fun parse(text: String): List<Device> {
        if(text.isBlank()) return emptyList()
        return text.lineSequence().filter { it.isNotBlank() }.map { line ->
            val m=Regex("^\\s*(cdrom|disk-ro|disk-rw)\\s*->\\s*\"((?:[^\"\\\\]|\\\\.)*)\"\\s*$").matchEntire(line)
                ?: error("Неизвестный ответ MSD: $line")
            Device(m.groupValues[1],unescape(m.groupValues[2]))
        }.toList()
    }
    fun active(abi: String) = parse(checked(cli(abi)+"get-mass-storage"))
    fun canonical(path: String) = File(path).canonicalPath.replace(Regex("^/sdcard(?=/|$)"),"/storage/emulated/0")
    fun set(abi: String, devices: List<Device>) {
        val args=devices.joinToString(" ") { d ->
            require(d.mode in listOf("cdrom","disk-ro","disk-rw")); require(d.path.startsWith("/storage/emulated/") && !d.path.contains('\u0000')) { "Неподдерживаемый путь: ${d.path}" }
            "-t ${d.mode} -f ${quote(d.path)}"
        }
        checked(cli(abi)+"set-mass-storage $args")
        val actual=active(abi).map { it.copy(path=canonical(it.path)) }
        val expected=devices.map { it.copy(path=canonical(it.path)) }
        check(actual.toSet()==expected.toSet()) { "MSD вернул другой набор устройств: $actual" }
    }
}
