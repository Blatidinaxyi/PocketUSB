package io.pocketusb.app

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal object ImageBridge {
    data class Entry(val name: String, val directory: Boolean, val size: Long)
    data class Contents(val format: String, val total: Long, val free: Long, val entries: List<Entry>)
    data class Pick(val uri: Uri, val name: String, val size: Long?)

    fun picked(context: Context, uri: Uri): Pick {
        var name = context.getString(R.string.file)
        var size: Long? = null
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    name = cursor.getString(0) ?: name
                    if (!cursor.isNull(1)) size = cursor.getLong(1).takeIf { it >= 0 }
                }
            }
        return Pick(uri, name, size)
    }

    fun list(image: File, folder: String): Contents = call(listOf("image-list", image.path, folder)) { output ->
        output.bufferedReader().use { reader ->
            val (format, total, free) = checkNotNull(reader.readLine()) { "Флешка не ответила" }.split(' ')
            val entries = reader.lineSequence().map { row ->
                val (kind, size, hex) = row.split(' ', limit = 3)
                val name = ByteArray(hex.length / 2) { index -> hex.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
                    .toString(Charsets.UTF_8)
                Entry(name, kind == "D", size.toLong())
            }.sortedWith(compareBy<Entry> { !it.directory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }).toList()
            Contents(format, total.toLong(), free.toLong(), entries)
        }
    }

    fun newFolder(image: File, path: String) = command("image-mkdir", image, path)

    fun remove(image: File, path: String) = command("image-remove", image, path)

    fun deleteImage(image: File) = command("image-delete", image)

    fun export(image: File, path: String, target: OutputStream, size: Long, progress: (Long, Long) -> Unit) {
        call(listOf("image-read", image.path, path)) { output ->
            val copied = copy(output, target, size, progress)
            check(copied == size) { "Размер файла изменился с момента открытия папки. Обнови список." }
        }
    }

    fun put(
        context: Context, image: File, path: String, source: Pick, replace: Boolean,
        progress: (Long, Long) -> Unit,
    ) {
        val backup = if (replace) File.createTempFile("replace-", ".backup", context.cacheDir) else null
        var keepBackup = false
        try {
            withSource(context, source) { bytes, input ->
                val args = listOf("image-put", image.path, path, bytes.toString()) + listOfNotNull(backup?.canonicalPath)
                call(args, { output -> copy(input, output, bytes, progress) }) { it.read() }
            }
        } catch (e: Exception) {
            keepBackup = backup != null &&
                (e.message.orEmpty().contains("IMAGE_RESTORE_FAILED") || e.message.orEmpty().contains("IMAGE_TIMEOUT"))
            if (keepBackup) throw IllegalStateException("Запись прервалась. Резервная копия сохранена.", RecoveryFile(backup!!, e))
            throw e
        } finally {
            if (!keepBackup) backup?.delete()
        }
    }

    class RecoveryFile(val backup: File, cause: Throwable) : Exception(cause)

    fun ventoy(image: File, size: Long, id: String, writeBootData: (OutputStream) -> Unit) {
        call(listOf("image-format-ventoy", image.path, size.toString(), id), writeBootData) { it.read() }
    }

    private fun command(op: String, image: File, vararg args: String) {
        call(listOf(op, image.path) + args) { it.read() }
    }

    private fun <T> call(
        args: List<String>, send: ((OutputStream) -> Unit)? = null, receive: (InputStream) -> T
    ): T {
        val command = (listOf(RootEngine.engine.absolutePath) + args).joinToString(" ", transform = RootEngine::quote)
        val process = ProcessBuilder("su", "-c", "exec $command").start()
        val errors = StringBuilder()
        val reader = thread(isDaemon = true) {
            runCatching {
                process.errorStream.bufferedReader().useLines { lines ->
                    lines.forEach { if (errors.length < 16000) errors.appendLine(it.take(1000)) }
                }
            }
        }
        val transfer = runCatching {
            process.outputStream.use { send?.invoke(it) }
            process.inputStream.use(receive)
        }
        if (!process.waitFor(120, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("IMAGE_TIMEOUT")
        }
        reader.join(2000)
        check(process.exitValue() == 0) {
            errors.toString().trim().ifBlank { transfer.exceptionOrNull()?.message ?: "ROOT или движок не ответил" }
        }
        return transfer.getOrThrow()
    }

    private fun <T> withSource(context: Context, source: Pick, useFile: (Long, InputStream) -> T): T {
        val resolver = context.contentResolver
        val bytes = source.size ?: resolver.openAssetFileDescriptor(source.uri, "r")?.use {
            it.length.takeIf { length -> length >= 0 }
        }
        if (bytes != null) {
            return requireNotNull(resolver.openInputStream(source.uri)).use { useFile(bytes, it) }
        }
        val staging = File.createTempFile("incoming-", ".part", context.cacheDir)
        try {
            requireNotNull(resolver.openInputStream(source.uri)).use { src ->
                staging.outputStream().use { src.copyTo(it, 1024 * 1024) }
            }
            return staging.inputStream().use { useFile(staging.length(), it) }
        } finally {
            staging.delete()
        }
    }

    private fun copy(src: InputStream, dst: OutputStream, size: Long, progress: (Long, Long) -> Unit): Long {
        val buffer = ByteArray(1024 * 1024)
        var transferred = 0L
        var updatedAt = 0L
        while (true) {
            val read = src.read(buffer)
            if (read < 0) break
            check(read.toLong() <= size - transferred) { "Источник изменился во время копирования." }
            dst.write(buffer, 0, read)
            transferred += read
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - updatedAt >= 180 || transferred == size) {
                progress(transferred, size)
                updatedAt = now
            }
        }
        dst.flush()
        return transferred
    }
}
